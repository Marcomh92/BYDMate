package com.bydmate.app.voice

import com.bydmate.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrModelSpecTest {

    @Test
    fun `GIGAAM_V3_RU and GIGAAM_V4_RU_EN match expected metadata and thresholds`() {
        val v3 = AsrModelSpec.GIGAAM_V3_RU
        assertEquals("gigaam-v3-ru", v3.id)
        assertEquals("gigaam-v3-ru", v3.dirName)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-ctc-giga-am-v3-russian-2025-12-16.tar.bz2",
            v3.url,
        )
        assertEquals(226L * 1024 * 1024, v3.archiveBytes)
        assertNull(v3.archiveSha256)
        assertEquals(226, v3.sizeMb)
        assertEquals(226L * 1024 * 1024 * 22 / 10, v3.requiredFreeBytes)
        assertFalse(v3.isCanary)

        val v4 = AsrModelSpec.GIGAAM_V4_RU_EN
        assertEquals("gigaam-v4-ru-en", v4.id)
        assertEquals("gigaam-v4-ru-en", v4.dirName)
        assertEquals(
            "https://github.com/AndyShaman/BYDMate/releases/download/asr-gigaam-v4/" +
                "sherpa-onnx-nemo-ctc-gigaam-v4-ru-en-int8.tar.bz2",
            v4.url,
        )
        assertEquals(160_261_337L, v4.archiveBytes)
        assertEquals("6191bd6a3f666b4cdeb449d7629b08875de0aaf40afd512426fc27a31b3d064e", v4.archiveSha256)
        assertEquals(153, v4.sizeMb)
        assertEquals(450L * 1024 * 1024, v4.requiredFreeBytes)
        assertFalse(v4.isCanary)
    }

    @Test
    fun `CANARY_ES matches expected metadata and pinned sha256`() {
        val canary = AsrModelSpec.CANARY_ES
        assertEquals("canary-es", canary.id)
        assertEquals("canary-es", canary.dirName)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8.tar.bz2",
            canary.url,
        )
        assertEquals(153_692_328L, canary.archiveBytes)
        assertEquals("7a38ed8b13f014ad632b09ff8d22e0c6f1359dd046af9235d281dfae841b9ab9", canary.archiveSha256)
        assertEquals(147, canary.sizeMb)
        assertEquals(380L * 1024 * 1024, canary.requiredFreeBytes)
        assertTrue(canary.isCanary)
    }

    @Test
    fun `ALL lists the six specs in download order`() {
        assertEquals(
            listOf(
                AsrModelSpec.GIGAAM_V3_RU,
                AsrModelSpec.GIGAAM_V4_RU_EN,
                AsrModelSpec.CANARY_ES,
                AsrModelSpec.PARAKEET_TDT_V3,
                AsrModelSpec.WHISPER_LARGE_V3_TURBO,
                AsrModelSpec.WHISPER_TINY,
            ),
            AsrModelSpec.ALL,
        )
    }

    @Test
    fun `PARAKEET_TDT_V3 matches pinned metadata, transducer files and languages`() {
        val p = AsrModelSpec.PARAKEET_TDT_V3
        assertEquals("parakeet-tdt-v3", p.id)
        assertEquals("parakeet-tdt-v3", p.dirName)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2",
            p.url,
        )
        assertEquals(488_251_891L, p.archiveBytes)
        assertEquals("a2bc508667e1016024d4a335627c1f3d866a0b9e70a2279fed299b18e756e3d1", p.archiveSha256)
        assertEquals(466, p.sizeMb)
        assertEquals(1_400_000_000L, p.requiredFreeBytes)
        assertEquals(AsrModelFamily.NEMO_TRANSDUCER, p.family)
        assertTrue(p.isTransducer)
        assertFalse(p.isWhisper)
        assertFalse(p.isCanary)
        assertEquals("nemo_transducer", p.modelType)
        assertEquals("CC-BY-4.0", p.licence)
        assertEquals(
            listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"),
            p.files.required(),
        )
        assertEquals(setOf("ru", "en", "es", "pl", "ro", "uk", "de", "nl"), p.languages)
        assertNull(p.whisperLang)
    }

    @Test
    fun `WHISPER_LARGE_V3_TURBO matches pinned metadata and Dutch whisper flags`() {
        val t = AsrModelSpec.WHISPER_LARGE_V3_TURBO
        assertEquals("whisper-turbo", t.id)
        assertEquals("whisper-turbo", t.dirName)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-whisper-turbo.tar.bz2",
            t.url,
        )
        assertEquals(563_790_207L, t.archiveBytes)
        assertEquals("b11acbbcd660b44a8e0df33724feb5aaa709cf65668f2823d59f656312544f22", t.archiveSha256)
        assertEquals(538, t.sizeMb)
        assertEquals(1_930_000_000L, t.requiredFreeBytes)
        assertEquals(AsrModelFamily.WHISPER, t.family)
        assertTrue(t.isWhisper)
        assertEquals("nl", t.whisperLang)
        assertEquals(setOf("nl"), t.languages)
        assertEquals(
            listOf("turbo-encoder.int8.onnx", "turbo-decoder.int8.onnx", "turbo-tokens.txt"),
            t.files.required(),
        )
    }

    @Test
    fun `every spec carries a distinct non-zero labelRes from the catalog`() {
        AsrModelSpec.ALL.forEach { spec ->
            assertTrue("${spec.id} labelRes must be set", spec.labelRes != 0)
        }
        assertEquals(
            AsrModelSpec.ALL.size,
            AsrModelSpec.ALL.map { it.labelRes }.distinct().size,
        )
        assertEquals(
            R.string.settings_stt_model_gigaam_v4,
            AsrModelSpec.GIGAAM_V4_RU_EN.labelRes,
        )
        assertEquals(
            R.string.settings_stt_model_parakeet,
            AsrModelSpec.PARAKEET_TDT_V3.labelRes,
        )
    }

    @Test
    fun `partialsCapable is true only for the CTC family`() {
        assertTrue(AsrModelSpec.GIGAAM_V3_RU.partialsCapable)
        assertTrue(AsrModelSpec.GIGAAM_V4_RU_EN.partialsCapable)
        assertFalse(AsrModelSpec.CANARY_ES.partialsCapable)
        assertFalse(AsrModelSpec.PARAKEET_TDT_V3.partialsCapable)
        assertFalse(AsrModelSpec.WHISPER_LARGE_V3_TURBO.partialsCapable)
        assertFalse(AsrModelSpec.WHISPER_TINY.partialsCapable)
    }

    @Test
    fun `byId resolves every catalog id and rejects unknown or null`() {
        AsrModelSpec.ALL.forEach { spec -> assertEquals(spec, AsrModelSpec.byId(spec.id)) }
        assertNull(AsrModelSpec.byId("no-such-model"))
        assertNull(AsrModelSpec.byId(null))
        assertNull(AsrModelSpec.byId(""))
    }

    @Test
    fun `candidatesFor excludes legacy v3 and puts the automatic baseline first`() {
        // RU: v4 baseline first, Parakeet also selectable; legacy v3 never offered.
        assertEquals(
            listOf(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.PARAKEET_TDT_V3),
            AsrModelSpec.candidatesFor(VoiceLanguage.RU),
        )
        assertEquals(
            listOf(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.PARAKEET_TDT_V3),
            AsrModelSpec.candidatesFor(VoiceLanguage.EN),
        )
        assertEquals(
            listOf(AsrModelSpec.CANARY_ES, AsrModelSpec.PARAKEET_TDT_V3),
            AsrModelSpec.candidatesFor(VoiceLanguage.ES),
        )
        // NL: Parakeet baseline first, then Whisper turbo, then legacy tiny stopgap.
        assertEquals(
            listOf(AsrModelSpec.PARAKEET_TDT_V3, AsrModelSpec.WHISPER_LARGE_V3_TURBO, AsrModelSpec.WHISPER_TINY),
            AsrModelSpec.candidatesFor(VoiceLanguage.NL),
        )
        // PL/DE: Parakeet is the only offline candidate.
        assertEquals(listOf(AsrModelSpec.PARAKEET_TDT_V3), AsrModelSpec.candidatesFor(VoiceLanguage.PL))
        assertEquals(listOf(AsrModelSpec.PARAKEET_TDT_V3), AsrModelSpec.candidatesFor(VoiceLanguage.DE))
        // KK/UZ/TR/AR: no offline candidate at all.
        assertTrue(AsrModelSpec.candidatesFor(VoiceLanguage.KK).isEmpty())
        assertTrue(AsrModelSpec.candidatesFor(VoiceLanguage.TR).isEmpty())
    }

    @Test
    fun `forLanguage maps RU and EN to v4, ES to CANARY_ES, NL to PARAKEET_TDT_V3, and the rest to null`() {
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.forLanguage(VoiceLanguage.RU))
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.forLanguage(VoiceLanguage.EN))
        assertEquals(AsrModelSpec.CANARY_ES, AsrModelSpec.forLanguage(VoiceLanguage.ES))
        assertEquals(AsrModelSpec.PARAKEET_TDT_V3, AsrModelSpec.forLanguage(VoiceLanguage.NL))
        listOf(
            VoiceLanguage.PL,
            VoiceLanguage.RO,
            VoiceLanguage.UK,
            VoiceLanguage.KK,
            VoiceLanguage.UZ,
            VoiceLanguage.AR,
            VoiceLanguage.DE,
            VoiceLanguage.TR,
        ).forEach { lang ->
            assertNull(lang.name, AsrModelSpec.forLanguage(lang))
        }
    }

    @Test
    fun `WHISPER_TINY matches expected metadata, pinned sha256, and Dutch-only whisper flags`() {
        val tiny = AsrModelSpec.WHISPER_TINY
        assertEquals("whisper-tiny", tiny.id)
        assertEquals("whisper-tiny", tiny.dirName)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-whisper-tiny.tar.bz2",
            tiny.url,
        )
        assertEquals(116_204_861L, tiny.archiveBytes)
        assertEquals("c46116994e539aa165266d96b325252728429c12535eb9d8b6a2b10f129e66b1", tiny.archiveSha256)
        assertEquals(111, tiny.sizeMb)
        assertEquals(400L * 1024 * 1024, tiny.requiredFreeBytes)
        assertFalse(tiny.isCanary)
        assertTrue(tiny.isWhisper)
        assertEquals("nl", tiny.whisperLang)
    }

    @Test
    fun `runnableForLanguage for Dutch prefers Parakeet, falls back to Whisper tiny, else null`() {
        assertEquals(
            AsrModelSpec.PARAKEET_TDT_V3,
            AsrModelSpec.runnableForLanguage(VoiceLanguage.NL) { true },
        )
        assertEquals(
            AsrModelSpec.WHISPER_TINY,
            AsrModelSpec.runnableForLanguage(VoiceLanguage.NL) { it == AsrModelSpec.WHISPER_TINY },
        )
        assertNull(
            "Dutch with neither Parakeet nor Whisper tiny installed must use cloud, not a half-ready recognizer",
            AsrModelSpec.runnableForLanguage(VoiceLanguage.NL) { it == AsrModelSpec.WHISPER_LARGE_V3_TURBO },
        )
        assertNull(AsrModelSpec.runnableForLanguage(VoiceLanguage.NL) { false })
    }
}
