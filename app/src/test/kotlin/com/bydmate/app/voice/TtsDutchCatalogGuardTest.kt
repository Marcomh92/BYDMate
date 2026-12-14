package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards the Dutch catalog (A10): CC0-only licences, checksums, quality tiers and provenance. */
class TtsDutchCatalogGuardTest {

    private val dutch = TtsVoiceCatalog.ALL.filter { it.speaks(VoiceLanguage.NL) }

    @Test
    fun `the dutch catalog is exactly the five owner-approved voices`() {
        assertEquals(setOf("pim", "nathalie", "alex", "ronnie", "rdh"), dutch.map { it.id }.toSet())
    }

    @Test
    fun `every dutch voice carries a non-blank licence`() {
        dutch.forEach { v ->
            assertTrue(v.id, v.licence.isNotBlank())
        }
    }

    @Test
    fun `every dutch voice is cc0 and carries no nc nd marker`() {
        dutch.forEach { v ->
            assertTrue("${v.id}: '${v.licence}'", v.licence.startsWith("CC0"))
            val lower = v.licence.lowercase()
            listOf("nc", "nd", "noncommercial", "non-commercial", "noderiv").forEach { marker ->
                assertFalse("${v.id}: '${v.licence}'", marker in lower)
            }
        }
    }

    @Test
    fun `every dutch voice is a medium quality piper voice speaking only NL`() {
        dutch.forEach { v ->
            assertEquals(v.id, TtsVoiceEngine.PIPER, v.engine)
            assertEquals(v.id, TtsVoiceQuality.MEDIUM, v.quality)
            assertEquals(v.id, setOf("nl"), v.languages)
        }
    }

    @Test
    fun `int8 dutch voices pin their sha256 while the fp32 rdh ships without one`() {
        assertEquals(
            "10433635e34020dced7067b84880c2c7b91c1b9b861e9be8b1a832ead891880e",
            TtsVoiceCatalog.byId("pim").sha256,
        )
        assertEquals(
            "f2cdeb555eacbdd053e5d63c4d0120464161a962f9fe3bf9aac47ecc57ac90ac",
            TtsVoiceCatalog.byId("nathalie").sha256,
        )
        assertEquals(
            "ea4f024bf5e113435d70d828586b9f7153100d8365eb8d93236ccaf069045bb9",
            TtsVoiceCatalog.byId("alex").sha256,
        )
        assertEquals(
            "eb16022c9c8ee48b75dc833e8a8b04e08730929ea68cde9b67e2dc712f988978",
            TtsVoiceCatalog.byId("ronnie").sha256,
        )
        val rdh = TtsVoiceCatalog.byId("rdh")
        assertTrue("rdh", rdh.sha256.isBlank())
        // The fp32 medium archive (67 MB) is the only non-int8 Dutch archive.
        assertTrue(rdh.url.endsWith("vits-piper-nl_BE-rdh-medium.tar.bz2"))
        assertEquals(67, rdh.sizeMb)
    }

    @Test
    fun `pim and nathalie provenance matches the upstream sherpa release`() {
        assertEquals("nl-pim", TtsVoiceCatalog.byId("pim").modelDirId)
        assertEquals("nl-nathalie", TtsVoiceCatalog.byId("nathalie").modelDirId)
        assertTrue(TtsVoiceCatalog.byId("pim").url.contains("vits-piper-nl_NL-pim-medium-int8.tar.bz2"))
        assertTrue(TtsVoiceCatalog.byId("nathalie").url.contains("vits-piper-nl_BE-nathalie-medium-int8.tar.bz2"))
    }

    @Test
    fun `nathalie notes the Hi-Fi TTS attribution on its CC0 base`() {
        assertTrue("Hi-Fi TTS" in TtsVoiceCatalog.byId("nathalie").licence)
    }
}
