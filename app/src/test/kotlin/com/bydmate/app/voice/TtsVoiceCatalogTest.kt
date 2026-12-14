package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsVoiceCatalogTest {

    @Test fun `piper voices use the k2-fsa release url pattern`() {
        listOf("ruslan", "irina").forEach { id ->
            val v = TtsVoiceCatalog.byId(id)
            assertEquals(TtsVoiceEngine.PIPER, v.engine)
            assertEquals(
                "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-ru_RU-$id-medium-int8.tar.bz2",
                v.url)
        }
    }

    // The Piper 1.5 Dmitri, repacked for sherpa-onnx 1.13.3 (multi-char vowel-cluster tokens
    // dropped), lives in our own release. Same modelDirId, so the update replaces the old
    // voice in place instead of leaving it behind.
    @Test fun `dmitri comes from our tts-voices-v2 release as archive revision 2`() {
        val v = TtsVoiceCatalog.byId("dmitri")
        assertEquals(TtsVoiceEngine.PIPER, v.engine)
        assertEquals("dmitri", v.modelDirId)
        assertEquals(
            "https://github.com/AndyShaman/BYDMate/releases/download/tts-voices-v2/vits-piper-ru_RU-dmitri-medium-int8.tar.bz2",
            v.url)
        assertEquals(2, v.archiveRevision)
    }

    // A revision above 1 makes every install with that voice downloaded fetch it again:
    // only voices whose archive really changed may carry one (Supertonic is 145 MB).
    @Test fun `every voice except dmitri stays on archive revision 1`() {
        TtsVoiceCatalog.ALL.filter { it.id != "dmitri" }.forEach { v ->
            assertEquals(v.id, 1, v.archiveRevision)
        }
    }

    @Test fun `supertonic voices share one archive and differ by speaker`() {
        val mark = TtsVoiceCatalog.byId("mark")
        val sofia = TtsVoiceCatalog.byId("sofia")
        assertEquals(TtsVoiceEngine.SUPERTONIC, mark.engine)
        assertEquals(mark.url, sofia.url)
        assertEquals(mark.modelDirId, sofia.modelDirId)
        assertEquals(7, mark.speakerId)
        assertEquals(3, sofia.speakerId)
        assertEquals(TtsGender.MALE, mark.gender)
        assertEquals(TtsGender.FEMALE, sofia.gender)
        assertEquals("OpenRAIL-M", mark.licence)
        assertEquals("OpenRAIL-M", sofia.licence)
    }

    @Test fun `unknown and retired ids fall back to dmitri`() {
        assertEquals("dmitri", TtsVoiceCatalog.byId("artem").id)
        assertEquals("dmitri", TtsVoiceCatalog.byId("garbage").id)
    }

    @Test fun `counterpart swaps gender within engine and falls back across engines`() {
        assertEquals("irina", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("dmitri")).id)
        assertEquals("sofia", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("mark")).id)
        // alena is the only VITS_MULTI voice left: counterpart falls back to the default male
        assertEquals("dmitri", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("alena")).id)
    }

    @Test fun `voice languages separate Russian-only voices from Supertonic voices`() {
        listOf("dmitri", "ruslan", "irina", "alena").forEach { id ->
            val v = TtsVoiceCatalog.byId(id)
            assertEquals(id, setOf("ru"), v.languages)
            assertTrue(v.speaks(VoiceLanguage.RU))
            assertFalse(v.speaks(VoiceLanguage.EN))
        }
        val expectedSupertonic = setOf("ru", "en", "es", "pl", "ro", "uk", "ar", "de", "tr")
        listOf("mark", "sofia").forEach { id ->
            val v = TtsVoiceCatalog.byId(id)
            assertEquals(id, expectedSupertonic, v.languages)
            assertTrue(v.speaks(VoiceLanguage.EN))
            assertTrue(v.speaks(VoiceLanguage.ES))
            assertFalse(v.speaks(VoiceLanguage.KK))
        }
    }

    @Test fun `every non-Russian voice language belongs to SUPERTONIC except Dutch PIPER voices`() {
        for (voice in TtsVoiceCatalog.ALL) {
            for (code in voice.languages) {
                if (code == "ru") continue
                if (code == "nl") {
                    assertEquals(voice.id, TtsVoiceEngine.PIPER, voice.engine)
                    assertNull(voice.id, VoiceLanguage.fromCode(code).supertonicLang)
                } else {
                    assertEquals(voice.id, TtsVoiceEngine.SUPERTONIC, voice.engine)
                    assertEquals("${voice.id}/$code", code, VoiceLanguage.fromCode(code).supertonicLang)
                }
            }
        }
    }

    @Test fun `dutch piper voices speak only NL`() {
        val pim = TtsVoiceCatalog.byId("pim")
        val nathalie = TtsVoiceCatalog.byId("nathalie")
        assertEquals(TtsVoiceEngine.PIPER, pim.engine)
        assertEquals(TtsVoiceEngine.PIPER, nathalie.engine)
        assertEquals(TtsGender.MALE, pim.gender)
        assertEquals(TtsGender.FEMALE, nathalie.gender)
        assertEquals(setOf("nl"), pim.languages)
        assertEquals(setOf("nl"), nathalie.languages)
        assertTrue(pim.speaks(VoiceLanguage.NL))
        assertTrue(nathalie.speaks(VoiceLanguage.NL))
        assertFalse(pim.speaks(VoiceLanguage.RU))
        assertFalse(nathalie.speaks(VoiceLanguage.EN))
        assertEquals(21, pim.sizeMb)
        assertEquals(21, nathalie.sizeMb)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-nl_NL-pim-medium-int8.tar.bz2",
            pim.url,
        )
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-nl_BE-nathalie-medium-int8.tar.bz2",
            nathalie.url,
        )
        assertEquals("nl-pim", pim.modelDirId)
        assertEquals("nl-nathalie", nathalie.modelDirId)
        assertNotEquals(pim.modelDirId, nathalie.modelDirId)
    }

    // Two voices sharing a download dir would unpack one over the other, so every modelDirId
    // is unique — except mark/sofia, which are speakers of a single shared archive.
    @Test fun `modelDirIds are unique except the shared supertonic archive`() {
        val shared = TtsVoiceCatalog.ALL.groupBy { it.modelDirId }.filterValues { it.size > 1 }
        assertEquals(setOf("supertonic-ru"), shared.keys)
        assertEquals(setOf("mark", "sofia"), shared.getValue("supertonic-ru").map { it.id }.toSet())
    }

    @Test fun `byGender filters by language while preserving Russian catalog order`() {
        assertEquals(listOf("mark"), TtsVoiceCatalog.byGender(TtsGender.MALE, VoiceLanguage.EN).map { it.id })
        assertEquals(listOf("sofia"), TtsVoiceCatalog.byGender(TtsGender.FEMALE, VoiceLanguage.EN).map { it.id })
        assertEquals(
            listOf("pim", "alex", "ronnie", "rdh"),
            TtsVoiceCatalog.byGender(TtsGender.MALE, VoiceLanguage.NL).map { it.id },
        )
        assertEquals(listOf("nathalie"), TtsVoiceCatalog.byGender(TtsGender.FEMALE, VoiceLanguage.NL).map { it.id })
        assertTrue(TtsVoiceCatalog.byGender(TtsGender.MALE, VoiceLanguage.KK).isEmpty())
        assertTrue(TtsVoiceCatalog.byGender(TtsGender.FEMALE, VoiceLanguage.UZ).isEmpty())
        // Russian filtering preserves catalog order; the Dutch-only voices sit at the end.
        assertEquals(
            listOf("dmitri", "ruslan", "mark"),
            TtsVoiceCatalog.byGender(TtsGender.MALE, VoiceLanguage.RU).map { it.id },
        )
        assertEquals(
            listOf("alena", "irina", "sofia"),
            TtsVoiceCatalog.byGender(TtsGender.FEMALE, VoiceLanguage.RU).map { it.id },
        )
    }

    @Test fun `counterpart picks opposite-gender voice speaking the language or keeps the voice when none speaks it`() {
        assertEquals("sofia", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("mark"), VoiceLanguage.EN).id)
        assertEquals("sofia", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("dmitri"), VoiceLanguage.EN).id)
        assertEquals(
            TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("dmitri")),
            TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("dmitri"), VoiceLanguage.RU),
        )
        // No other-gender voice speaks Kazakh: swapping would silence the reply, so dmitri is kept.
        assertEquals(
            TtsVoiceCatalog.byId("dmitri"),
            TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("dmitri"), VoiceLanguage.KK),
        )
        // Dutch pairs within the PIPER engine for Dutch; the bare counterpart stays engine-wide.
        assertEquals("nathalie", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("pim"), VoiceLanguage.NL).id)
        assertEquals("pim", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("nathalie"), VoiceLanguage.NL).id)
        assertEquals("irina", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("pim")).id)
        assertEquals("irina", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("pim"), VoiceLanguage.RU).id)
    }

    @Test fun `alex ronnie and rdh are dutch piper voices with their own dirs and sizes`() {
        val alex = TtsVoiceCatalog.byId("alex")
        val ronnie = TtsVoiceCatalog.byId("ronnie")
        val rdh = TtsVoiceCatalog.byId("rdh")
        listOf(alex, ronnie, rdh).forEach { v ->
            assertEquals(v.id, TtsVoiceEngine.PIPER, v.engine)
            assertEquals(v.id, TtsGender.MALE, v.gender)
            assertEquals(v.id, setOf("nl"), v.languages)
            assertTrue(v.id, v.speaks(VoiceLanguage.NL))
            assertFalse(v.id, v.speaks(VoiceLanguage.RU))
            assertFalse(v.id, v.speaks(VoiceLanguage.EN))
        }
        assertEquals("nl-alex", alex.modelDirId)
        assertEquals("nl-ronnie", ronnie.modelDirId)
        assertEquals("nl-rdh", rdh.modelDirId)
        assertEquals(21, alex.sizeMb)
        assertEquals(21, ronnie.sizeMb)
        assertEquals(67, rdh.sizeMb)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-nl_NL-alex-medium-int8.tar.bz2",
            alex.url,
        )
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-nl_NL-ronnie-medium-int8.tar.bz2",
            ronnie.url,
        )
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-nl_BE-rdh-medium.tar.bz2",
            rdh.url,
        )
    }

    @Test fun `dutch licences are cc0 and only the fp32 rdh ships without a checksum`() {
        assertEquals("CC0-1.0", TtsVoiceCatalog.byId("alex").licence)
        assertEquals("CC0-1.0", TtsVoiceCatalog.byId("ronnie").licence)
        assertEquals("CC0-1.0", TtsVoiceCatalog.byId("rdh").licence)
        // Exact checksums are pinned by TtsDutchCatalogGuardTest; here only presence/absence.
        assertTrue(TtsVoiceCatalog.byId("alex").sha256.isNotBlank())
        assertTrue(TtsVoiceCatalog.byId("ronnie").sha256.isNotBlank())
        // The int8 rdh archive was never published, so the fp32 voice carries no checksum.
        assertTrue(TtsVoiceCatalog.byId("rdh").sha256.isBlank())
    }

    @Test fun `counterpart pairs the new dutch voices within dutch`() {
        assertEquals("nathalie", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("alex"), VoiceLanguage.NL).id)
        assertEquals("nathalie", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("ronnie"), VoiceLanguage.NL).id)
        assertEquals("nathalie", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("rdh"), VoiceLanguage.NL).id)
        assertEquals("pim", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("nathalie"), VoiceLanguage.NL).id)
    }
}
