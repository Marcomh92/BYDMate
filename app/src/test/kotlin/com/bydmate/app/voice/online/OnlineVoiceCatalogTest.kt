package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineVoiceCatalogTest {

    // Missing or misspelled Gemini voice ids would break the 30-voice picker or change defaults for existing users.
    @Test
    fun `gemini exposes 30 voices split by gender with null labelRes and Charon Kore defaults`() {
        val expectedMale = setOf(
            "Achird", "Algenib", "Algieba", "Alnilam", "Charon", "Enceladus", "Fenrir", "Iapetus",
            "Orus", "Puck", "Rasalgethi", "Sadachbia", "Sadaltager", "Schedar", "Umbriel", "Zubenelgenubi",
        )
        val expectedFemale = setOf(
            "Achernar", "Aoede", "Autonoe", "Callirrhoe", "Despina", "Erinome", "Gacrux", "Kore",
            "Laomedeia", "Leda", "Pulcherrima", "Sulafat", "Vindemiatrix", "Zephyr",
        )

        val all = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.GEMINI)
        val male = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.GEMINI, TtsGender.MALE)
        val female = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.GEMINI, TtsGender.FEMALE)

        assertEquals(30, all.size)
        assertEquals(expectedMale, male.map { it.id }.toSet())
        assertEquals(expectedFemale, female.map { it.id }.toSet())
        assertTrue(all.all { it.labelRes == null })
        assertEquals("Charon", OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.GEMINI, TtsGender.MALE).id)
        assertEquals("Kore", OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.GEMINI, TtsGender.FEMALE).id)
    }

    // Missing Seed labels or duplicate names would show raw API ids or ambiguous rows in the settings picker.
    @Test
    fun `seed exposes 9 male and 8 female voices with distinct non-null labels and Pavel Olena defaults`() {
        val expectedMale = setOf(
            "vlad", "pavel", "m11", "vadim", "newstamer",
            "cstamer", "audiobooktamerl", "ben", "audiobookmale602",
        ).map { "multi_male_${it}_v3_uranus_bigtts" }.toSet()
        val expectedFemale = setOf(
            "irinae", "audiobookolen", "csirina", "liveolena",
            "af07", "emoserafima", "cs902", "natasha",
        ).map { "multi_female_${it}_v3_uranus_bigtts" }.toSet()

        val all = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED)
        val male = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, TtsGender.MALE)
        val female = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, TtsGender.FEMALE)

        assertEquals(17, all.size)
        assertEquals(expectedMale, male.map { it.id }.toSet())
        assertEquals(expectedFemale, female.map { it.id }.toSet())
        assertTrue(all.all { it.labelRes != null })
        assertEquals(all.size, all.map { it.labelRes }.toSet().size)
        assertEquals(
            "multi_male_pavel_v3_uranus_bigtts",
            OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.SEED, TtsGender.MALE).id,
        )
        assertEquals(
            "multi_female_audiobookolen_v3_uranus_bigtts",
            OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.SEED, TtsGender.FEMALE).id,
        )
    }

    // Corrupted, unknown, or wrong-gender stored voice ids must fall back to the gender default instead of failing synthesis.
    @Test
    fun `resolve returns valid matching-gender voice or falls back to default`() {
        val seedMaleDefault = OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.SEED, TtsGender.MALE)

        val fromNull: OnlineVoice = OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.SEED, TtsGender.MALE, null)
        val fromValid: OnlineVoice = OnlineVoiceCatalog.resolve(
            OnlineVoiceCatalog.SEED,
            TtsGender.MALE,
            "multi_male_vlad_v3_uranus_bigtts",
        )
        val fromOtherGender: OnlineVoice = OnlineVoiceCatalog.resolve(
            OnlineVoiceCatalog.SEED,
            TtsGender.MALE,
            "multi_female_natasha_v3_uranus_bigtts",
        )
        val fromUnknown: OnlineVoice = OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.SEED, TtsGender.MALE, "garbage")

        assertEquals(seedMaleDefault, fromNull)
        assertEquals("multi_male_vlad_v3_uranus_bigtts", fromValid.id)
        assertEquals(TtsGender.MALE, fromValid.gender)
        assertEquals(seedMaleDefault, fromOtherGender)
        assertEquals(seedMaleDefault, fromUnknown)
    }

    // Sources without a selectable online catalog must return an empty list so the UI does not show bogus voice chips.
    @Test
    fun `voices returns empty list for minimax and offline sources`() {
        assertTrue(OnlineVoiceCatalog.voices("minimax").isEmpty())
        assertTrue(OnlineVoiceCatalog.voices("offline").isEmpty())
    }

    // Preference keys must stay stable across releases so saved voice selections survive app updates.
    @Test
    fun `prefKey formats source and gender suffix`() {
        assertEquals("tts_online_voice_seed_m", OnlineVoiceCatalog.prefKey(OnlineVoiceCatalog.SEED, TtsGender.MALE))
        assertEquals("tts_online_voice_gemini_f", OnlineVoiceCatalog.prefKey(OnlineVoiceCatalog.GEMINI, TtsGender.FEMALE))
    }

    @Test
    fun `every Gemini voice speaks all 12 supported language codes`() {
        val allCodes = VoiceLanguage.entries.map { it.code }.toSet()
        for (voice in OnlineVoiceCatalog.voices(OnlineVoiceCatalog.GEMINI)) {
            assertEquals(voice.id, allCodes, voice.languages)
        }
    }

    @Test
    fun `seed voices filter by language with only Pavel and Olena speaking non-Russian supported languages`() {
        assertEquals(
            OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, TtsGender.MALE),
            OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, TtsGender.MALE, VoiceLanguage.RU),
        )
        assertEquals(
            OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, TtsGender.FEMALE),
            OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, TtsGender.FEMALE, VoiceLanguage.RU),
        )
        val nonRuSupported = listOf(
            VoiceLanguage.EN, VoiceLanguage.ES, VoiceLanguage.PL, VoiceLanguage.RO, VoiceLanguage.UK,
            VoiceLanguage.AR, VoiceLanguage.DE, VoiceLanguage.TR,
        )
        for (lang in nonRuSupported) {
            assertEquals(
                lang.name,
                listOf("multi_male_pavel_v3_uranus_bigtts"),
                OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, TtsGender.MALE, lang).map { it.id },
            )
            assertEquals(
                lang.name,
                listOf("multi_female_audiobookolen_v3_uranus_bigtts"),
                OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, TtsGender.FEMALE, lang).map { it.id },
            )
        }
        assertTrue(OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, TtsGender.MALE, VoiceLanguage.KK).isEmpty())
        assertTrue(OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, TtsGender.FEMALE, VoiceLanguage.UZ).isEmpty())
    }

    @Test
    fun `supports reports language availability per TTS source`() {
        for (lang in VoiceLanguage.entries) {
            assertTrue(lang.name, OnlineVoiceCatalog.supports(OnlineVoiceCatalog.GEMINI, lang))
            assertFalse(lang.name, OnlineVoiceCatalog.supports("offline", lang))
            assertFalse(lang.name, OnlineVoiceCatalog.supports("nope", lang))
        }
        assertFalse(OnlineVoiceCatalog.supports(OnlineVoiceCatalog.SEED, VoiceLanguage.KK))
        assertFalse(OnlineVoiceCatalog.supports(OnlineVoiceCatalog.SEED, VoiceLanguage.UZ))
        assertFalse(OnlineVoiceCatalog.supports(OnlineVoiceCatalog.SEED, VoiceLanguage.NL))
        (VoiceLanguage.entries - setOf(VoiceLanguage.KK, VoiceLanguage.UZ, VoiceLanguage.NL)).forEach { lang ->
            assertTrue(lang.name, OnlineVoiceCatalog.supports(OnlineVoiceCatalog.SEED, lang))
        }
        assertTrue(OnlineVoiceCatalog.supports("minimax", VoiceLanguage.RU))
        VoiceLanguage.entries.filter { it != VoiceLanguage.RU }.forEach { lang ->
            assertFalse(lang.name, OnlineVoiceCatalog.supports("minimax", lang))
        }
    }

    @Test
    fun `resolve with language picks stored voice when it speaks language, else default for language or null`() {
        val pavel = OnlineVoiceCatalog.findById(OnlineVoiceCatalog.SEED, "multi_male_pavel_v3_uranus_bigtts")
        val vlad = OnlineVoiceCatalog.findById(OnlineVoiceCatalog.SEED, "multi_male_vlad_v3_uranus_bigtts")
        val geminiFemaleDefault = OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.GEMINI, TtsGender.FEMALE)

        assertEquals(
            pavel,
            OnlineVoiceCatalog.resolve(
                OnlineVoiceCatalog.SEED,
                TtsGender.MALE,
                "multi_male_vlad_v3_uranus_bigtts",
                VoiceLanguage.DE,
            ),
        )
        assertEquals(
            vlad,
            OnlineVoiceCatalog.resolve(
                OnlineVoiceCatalog.SEED,
                TtsGender.MALE,
                "multi_male_vlad_v3_uranus_bigtts",
                VoiceLanguage.RU,
            ),
        )
        assertNull(OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.SEED, TtsGender.MALE, null, VoiceLanguage.KK))
        assertEquals(
            "Kore",
            OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.GEMINI, TtsGender.FEMALE, "Kore", VoiceLanguage.AR)?.id,
        )
        assertEquals(
            geminiFemaleDefault,
            OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.GEMINI, TtsGender.FEMALE, "Puck", VoiceLanguage.AR),
        )
    }

    // ElevenLabs pre-made voices: stable ids available to every account, one default per gender.
    @Test
    fun `elevenlabs exposes 4 male and 4 female voices with distinct labels and Antoni Rachel defaults`() {
        val expectedMale = setOf(
            "ErXwobaYiN019PkySvjV", "TxGEqnHWrfWFTfGW9XjX", "VR6AewLTigWG4xSOukaG", "pNInz6obpgDQGcFmaJgB",
        )
        val expectedFemale = setOf(
            "21m00Tcm4TlvDq8ikWAM", "AZnzlk1XvdvUeBnXmlld", "EXAVITQu4vr4xnSDxMaL", "MF3mGyEYCl7XYWbV9V6O",
        )

        val all = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.ELEVENLABS)
        val male = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.ELEVENLABS, TtsGender.MALE)
        val female = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.ELEVENLABS, TtsGender.FEMALE)

        assertEquals(8, all.size)
        assertEquals(expectedMale, male.map { it.id }.toSet())
        assertEquals(expectedFemale, female.map { it.id }.toSet())
        assertTrue(all.all { it.labelRes != null })
        assertEquals(all.size, all.map { it.labelRes }.toSet().size)
        assertEquals(
            "ErXwobaYiN019PkySvjV",
            OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.ELEVENLABS, TtsGender.MALE).id,
        )
        assertEquals(
            "21m00Tcm4TlvDq8ikWAM",
            OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.ELEVENLABS, TtsGender.FEMALE).id,
        )
    }

    @Test
    fun `every ElevenLabs voice speaks all 12 supported language codes`() {
        val allCodes = VoiceLanguage.entries.map { it.code }.toSet()
        for (voice in OnlineVoiceCatalog.voices(OnlineVoiceCatalog.ELEVENLABS)) {
            assertEquals(voice.id, allCodes, voice.languages)
        }
        for (lang in VoiceLanguage.entries) {
            assertTrue(lang.name, OnlineVoiceCatalog.supports(OnlineVoiceCatalog.ELEVENLABS, lang))
        }
    }

    // Chirp reuses the Gemini star names over Cloud TTS languages: the same stored star
    // must resolve under both sources, and KK/UZ (no Chirp voices) must come up empty.
    @Test
    fun `chirp exposes the shared gemini star names over the chirp languages`() {
        val geminiMale = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.GEMINI, TtsGender.MALE).map { it.id }
        val geminiFemale = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.GEMINI, TtsGender.FEMALE).map { it.id }
        val chirpMale = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.CHIRP, TtsGender.MALE)
        val chirpFemale = OnlineVoiceCatalog.voices(OnlineVoiceCatalog.CHIRP, TtsGender.FEMALE)

        assertEquals(30, OnlineVoiceCatalog.voices(OnlineVoiceCatalog.CHIRP).size)
        assertEquals(geminiMale, chirpMale.map { it.id })
        assertEquals(geminiFemale, chirpFemale.map { it.id })
        assertTrue((chirpMale + chirpFemale).all { it.labelRes == null })
        assertTrue((chirpMale + chirpFemale).all { it.languages == OnlineProviderCatalog.CHIRP_LANGUAGES })
        assertEquals("Charon", OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.CHIRP, TtsGender.MALE).id)
        assertEquals("Kore", OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.CHIRP, TtsGender.FEMALE).id)
        assertEquals(
            "tts_online_voice_chirp_m",
            OnlineVoiceCatalog.prefKey(OnlineVoiceCatalog.CHIRP, TtsGender.MALE),
        )
        assertEquals(
            chirpMale,
            OnlineVoiceCatalog.voices(OnlineVoiceCatalog.CHIRP, TtsGender.MALE, VoiceLanguage.AR),
        )
        assertTrue(OnlineVoiceCatalog.voices(OnlineVoiceCatalog.CHIRP, TtsGender.MALE, VoiceLanguage.KK).isEmpty())
        assertTrue(OnlineVoiceCatalog.voices(OnlineVoiceCatalog.CHIRP, TtsGender.FEMALE, VoiceLanguage.UZ).isEmpty())
        assertTrue(OnlineVoiceCatalog.supports(OnlineVoiceCatalog.CHIRP, VoiceLanguage.AR))
        assertFalse(OnlineVoiceCatalog.supports(OnlineVoiceCatalog.CHIRP, VoiceLanguage.KK))
        assertFalse(OnlineVoiceCatalog.supports(OnlineVoiceCatalog.CHIRP, VoiceLanguage.UZ))
    }

    @Test
    fun `elevenlabs preference keys and resolve follow the catalog`() {
        assertEquals(
            "tts_online_voice_elevenlabs_m",
            OnlineVoiceCatalog.prefKey(OnlineVoiceCatalog.ELEVENLABS, TtsGender.MALE),
        )
        assertEquals(
            "tts_online_voice_elevenlabs_f",
            OnlineVoiceCatalog.prefKey(OnlineVoiceCatalog.ELEVENLABS, TtsGender.FEMALE),
        )
        val maleDefault = OnlineVoiceCatalog.defaultVoice(OnlineVoiceCatalog.ELEVENLABS, TtsGender.MALE)
        assertEquals(maleDefault, OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.ELEVENLABS, TtsGender.MALE, null))
        assertEquals(
            "TxGEqnHWrfWFTfGW9XjX",
            OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.ELEVENLABS, TtsGender.MALE, "TxGEqnHWrfWFTfGW9XjX").id,
        )
        // A female id stored for the male picker falls back to the male default.
        assertEquals(
            maleDefault,
            OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.ELEVENLABS, TtsGender.MALE, "21m00Tcm4TlvDq8ikWAM"),
        )
    }
}
