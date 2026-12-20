package com.bydmate.app.voice

import com.bydmate.app.assistant.ports.homeWorkSlotLabel
import com.bydmate.app.assistant.ports.normalizePlaceSlotLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C4.5 localized Home/Work keywords: two tiers over every supported language.
 * Slot labels (canonical + the localized Home/Work name per language) drive slot
 * normalization and the saved-Place link; spoken forms additionally drive navigation.
 * Adversary angles: spoken-only forms leaking into the label tier, Turkish dotted/dotless
 * i decomposition under Locale.ROOT, and blank/unknown text matching nothing.
 */
class HomeWorkPlaceKeywordsTest {

    @Test
    fun `every language localized Home and Work names are slot labels`() {
        assertEquals(12, VoiceLanguage.entries.size)
        for (language in VoiceLanguage.entries) {
            val homeName = VoiceOverlayText.homeWorkPlaceName(language, HomeWorkPlaceKeywords.HOME_KEYWORD)
            val workName = VoiceOverlayText.homeWorkPlaceName(language, HomeWorkPlaceKeywords.WORK_KEYWORD)
            assertTrue("$language home name blank", !homeName.isNullOrBlank())
            assertTrue("$language work name blank", !workName.isNullOrBlank())
            assertEquals("$language home label", "home", HomeWorkPlaceKeywords.slotLabel(homeName!!))
            assertEquals("$language work label", "work", HomeWorkPlaceKeywords.slotLabel(workName!!))
            assertEquals("$language home keyword", "home", HomeWorkPlaceKeywords.keywordSlot(homeName, language))
            assertEquals("$language work keyword", "work", HomeWorkPlaceKeywords.keywordSlot(workName, language))
        }
    }

    @Test
    fun `canonical slot accepts only the literal home and work words`() {
        assertEquals("home", HomeWorkPlaceKeywords.canonicalSlot("home"))
        assertEquals("home", HomeWorkPlaceKeywords.canonicalSlot(" HOME "))
        assertEquals("work", HomeWorkPlaceKeywords.canonicalSlot("Work"))
        // Localized and spoken forms are keywords/labels, never canonical.
        assertNull(HomeWorkPlaceKeywords.canonicalSlot("Casa"))
        assertNull(HomeWorkPlaceKeywords.canonicalSlot("домой"))
        assertNull(HomeWorkPlaceKeywords.canonicalSlot("office"))
        assertNull(HomeWorkPlaceKeywords.canonicalSlot("\u0414\u043E\u043C"))
    }

    @Test
    fun `M2 bare Casa Dom Werk Eve route only in their own language`() {
        // M2: the localized tiers are limited to the current voice language plus
        // English, so a bare word that is another language's slot word is a place
        // name for everyone else.
        assertEquals("home", HomeWorkPlaceKeywords.keywordSlot("Casa", VoiceLanguage.ES))
        assertNull(HomeWorkPlaceKeywords.keywordSlot("Casa", VoiceLanguage.EN))
        assertNull(HomeWorkPlaceKeywords.keywordSlot("Casa", VoiceLanguage.DE))
        assertNull(HomeWorkPlaceKeywords.keywordSlot("Casa", VoiceLanguage.NL))

        assertEquals("home", HomeWorkPlaceKeywords.keywordSlot("Dom", VoiceLanguage.PL))
        assertNull("German Dom (cathedral) must not route home", HomeWorkPlaceKeywords.keywordSlot("Dom", VoiceLanguage.DE))
        assertNull(HomeWorkPlaceKeywords.keywordSlot("Dom", VoiceLanguage.EN))
        assertNull(HomeWorkPlaceKeywords.keywordSlot("Dom", VoiceLanguage.ES))

        assertEquals("work", HomeWorkPlaceKeywords.keywordSlot("Werk", VoiceLanguage.NL))
        assertNull("German Werk must not route to work", HomeWorkPlaceKeywords.keywordSlot("Werk", VoiceLanguage.DE))
        assertNull(HomeWorkPlaceKeywords.keywordSlot("Werk", VoiceLanguage.EN))

        assertEquals("home", HomeWorkPlaceKeywords.keywordSlot("Eve", VoiceLanguage.TR))
        assertNull("Eve outside Turkish must not route home", HomeWorkPlaceKeywords.keywordSlot("Eve", VoiceLanguage.EN))
        assertNull(HomeWorkPlaceKeywords.keywordSlot("Eve", VoiceLanguage.DE))

        // Trimming and case folding ride the same language scope.
        assertEquals("home", HomeWorkPlaceKeywords.keywordSlot(" CASA ", VoiceLanguage.ES))
        assertNull(HomeWorkPlaceKeywords.keywordSlot(" CASA ", VoiceLanguage.EN))
    }

    @Test
    fun `M2 canonical home and work match in every language`() {
        for (language in VoiceLanguage.entries) {
            assertEquals("$language home", "home", HomeWorkPlaceKeywords.keywordSlot("home", language))
            assertEquals("$language work", "work", HomeWorkPlaceKeywords.keywordSlot("work", language))
            assertEquals("$language HOME", "home", HomeWorkPlaceKeywords.keywordSlot(" HOME ", language))
        }
    }

    @Test
    fun `M2 english spoken forms match in every language`() {
        for (language in VoiceLanguage.entries) {
            assertEquals("$language office", "work", HomeWorkPlaceKeywords.keywordSlot("office", language))
            assertEquals("$language the office", "work", HomeWorkPlaceKeywords.keywordSlot("the office", language))
            assertEquals("$language my home", "home", HomeWorkPlaceKeywords.keywordSlot("my home", language))
            assertEquals("$language my work", "work", HomeWorkPlaceKeywords.keywordSlot("my work", language))
        }
    }

    @Test
    fun `M2 own-language spoken forms resolve at home and stay out of the label tier`() {
        // (form, own language, rejection language): the form matches the slot only in
        // its own language; the expected slot is hard-coded per list below.
        val homeForms = listOf(
            Triple("nach Hause", VoiceLanguage.DE, VoiceLanguage.EN),
            Triple("zu Hause", VoiceLanguage.DE, VoiceLanguage.EN),
            Triple("heim", VoiceLanguage.DE, VoiceLanguage.EN),
            Triple("daheim", VoiceLanguage.DE, VoiceLanguage.EN),
            Triple("mi casa", VoiceLanguage.ES, VoiceLanguage.EN),
            Triple("a casa", VoiceLanguage.ES, VoiceLanguage.DE),
            Triple("en casa", VoiceLanguage.ES, VoiceLanguage.DE),
            Triple("do domu", VoiceLanguage.PL, VoiceLanguage.EN),
            Triple("w domu", VoiceLanguage.PL, VoiceLanguage.EN),
            Triple("m\u00F3j dom", VoiceLanguage.PL, VoiceLanguage.EN),
            Triple("naar huis", VoiceLanguage.NL, VoiceLanguage.DE),
            Triple("eve", VoiceLanguage.TR, VoiceLanguage.EN),
            Triple("evim", VoiceLanguage.TR, VoiceLanguage.EN),
            Triple("evde", VoiceLanguage.TR, VoiceLanguage.EN),
            Triple("acasa", VoiceLanguage.RO, VoiceLanguage.EN),
            Triple("uyga", VoiceLanguage.UZ, VoiceLanguage.EN),
            Triple("uyim", VoiceLanguage.UZ, VoiceLanguage.EN),
            Triple("uyda", VoiceLanguage.UZ, VoiceLanguage.EN),
            // Russian forms, via escapes to keep this file free of raw script.
            Triple("\u0434\u043E\u043C", VoiceLanguage.RU, VoiceLanguage.EN),
            Triple("\u0434\u043E\u043C\u0430", VoiceLanguage.RU, VoiceLanguage.EN),
            Triple("\u0434\u043E\u043C\u043E\u0439", VoiceLanguage.RU, VoiceLanguage.EN),
            Triple("\u0434\u043E\u043C\u0443", VoiceLanguage.RU, VoiceLanguage.EN),
        )
        for ((form, own, other) in homeForms) {
            assertEquals("home keyword $form/$own", "home", HomeWorkPlaceKeywords.keywordSlot(form, own))
            assertNull("home keyword $form/$other", HomeWorkPlaceKeywords.keywordSlot(form, other))
        }
        val workForms = listOf(
            Triple("zur Arbeit", VoiceLanguage.DE, VoiceLanguage.EN),
            Triple("bei der Arbeit", VoiceLanguage.DE, VoiceLanguage.EN),
            Triple("naar werk", VoiceLanguage.NL, VoiceLanguage.DE),
            Triple("op werk", VoiceLanguage.NL, VoiceLanguage.EN),
            Triple("mijn werk", VoiceLanguage.NL, VoiceLanguage.DE),
            Triple("do pracy", VoiceLanguage.PL, VoiceLanguage.EN),
            Triple("w pracy", VoiceLanguage.PL, VoiceLanguage.EN),
            // No "the office" entry: it is an English spoken form, and English forms
            // match in every language (see the English-forms test above), so it has
            // no cross-language negative; its positive coverage lives there.
            Triple("mi trabajo", VoiceLanguage.ES, VoiceLanguage.EN),
            Triple("al trabajo", VoiceLanguage.ES, VoiceLanguage.EN),
            Triple("en el trabajo", VoiceLanguage.ES, VoiceLanguage.EN),
            Triple("serviciu", VoiceLanguage.RO, VoiceLanguage.EN),
            Triple("la serviciu", VoiceLanguage.RO, VoiceLanguage.EN),
            Triple("serviciul", VoiceLanguage.RO, VoiceLanguage.EN),
            Triple("ishga", VoiceLanguage.UZ, VoiceLanguage.EN),
            Triple("ishda", VoiceLanguage.UZ, VoiceLanguage.EN),
            // Russian forms, via escapes to keep this file free of raw script.
            Triple("\u0440\u0430\u0431\u043E\u0442\u0443", VoiceLanguage.RU, VoiceLanguage.EN),
            Triple("\u043D\u0430 \u0440\u0430\u0431\u043E\u0442\u0443", VoiceLanguage.RU, VoiceLanguage.EN),
            Triple("\u0440\u0430\u0431\u043E\u0442\u044B", VoiceLanguage.RU, VoiceLanguage.EN),
            Triple("\u0441 \u0440\u0430\u0431\u043E\u0442\u044B", VoiceLanguage.RU, VoiceLanguage.EN),
        )
        for ((form, own, other) in workForms) {
            assertEquals("work keyword $form/$own", "work", HomeWorkPlaceKeywords.keywordSlot(form, own))
            assertNull("work keyword $form/$other", HomeWorkPlaceKeywords.keywordSlot(form, other))
        }
        // None of the spoken-only forms above is a slot label (Eve is spoken-only;
        // the Turkish label is the shorter Ev).
        for (form in listOf("office", "my home", "nach Hause", "mi casa", "zur Arbeit", "Eve", "naar werk")) {
            assertNull("spoken form leaked into label tier: $form", HomeWorkPlaceKeywords.slotLabel(form))
        }
        assertEquals("home", HomeWorkPlaceKeywords.slotLabel("Ev"))
    }

    @Test
    fun `Turkish dotted and dotless forms all resolve to work`() {
        // Locale.ROOT lowercases the localized name (capital dotted I + s) to dotted i plus a
        // combining dot above; the plain dotted and dotless spellings must match too.
        val localizedWork = VoiceOverlayText.homeWorkPlaceName(VoiceLanguage.TR, "work")!!
        assertEquals("work", HomeWorkPlaceKeywords.slotLabel(localizedWork))
        for (form in listOf("iş", "işe", "ış", "ışe", "IŞ", "İŞ", localizedWork)) {
            assertEquals("work keyword: $form", "work", HomeWorkPlaceKeywords.keywordSlot(form, VoiceLanguage.TR))
        }
        assertEquals("work", HomeWorkPlaceKeywords.slotLabel("İŞ"))
    }

    @Test
    fun `unknown and blank text match no slot`() {
        for (raw in listOf("", "   ", "gym", "airport", "homeless", "workshop")) {
            assertNull("keywordSlot($raw)", HomeWorkPlaceKeywords.keywordSlot(raw, VoiceLanguage.EN))
            assertNull("slotLabel($raw)", HomeWorkPlaceKeywords.slotLabel(raw))
            assertNull("canonicalSlot($raw)", HomeWorkPlaceKeywords.canonicalSlot(raw))
        }
    }

    @Test
    fun `normalizePlaceSlotLabel maps labels only and trims and lowercases the rest`() {
        assertEquals("home", normalizePlaceSlotLabel(" Casa "))
        assertEquals("home", normalizePlaceSlotLabel("\u0414\u043E\u043C"))
        assertEquals("home", normalizePlaceSlotLabel("Zuhause"))
        assertEquals("work", normalizePlaceSlotLabel("Trabajo"))
        // Spoken forms are not labels: they normalize to plain lowercase extra-slot labels.
        assertEquals("office", normalizePlaceSlotLabel("Office"))
        assertEquals("iş", normalizePlaceSlotLabel("IŞ"))
        assertEquals("gym", normalizePlaceSlotLabel(" Gym "))
        // RO label is "Acasă" (with ă); the plain "acasa" form is spoken-only.
        assertEquals("home", homeWorkSlotLabel("acas\u0103"))
        assertNull(homeWorkSlotLabel("acasa"))
        assertEquals("acasa", normalizePlaceSlotLabel("acasa"))
        assertNull(homeWorkSlotLabel("office"))
    }
}
