package com.bydmate.app.voice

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
    fun `ALL lists the four specs in download order`() {
        assertEquals(
            listOf(AsrModelSpec.GIGAAM_V3_RU, AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.CANARY_ES, AsrModelSpec.WHISPER_TINY),
            AsrModelSpec.ALL,
        )
    }

    @Test
    fun `forLanguage maps RU and EN to v4, ES to CANARY_ES, NL to WHISPER_TINY, and the rest to null`() {
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.forLanguage(VoiceLanguage.RU))
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.forLanguage(VoiceLanguage.EN))
        assertEquals(AsrModelSpec.CANARY_ES, AsrModelSpec.forLanguage(VoiceLanguage.ES))
        assertEquals(AsrModelSpec.WHISPER_TINY, AsrModelSpec.forLanguage(VoiceLanguage.NL))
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
    fun `runnableForLanguage keeps cloud transcription for Dutch until Whisper is installed`() {
        assertEquals(
            AsrModelSpec.WHISPER_TINY,
            AsrModelSpec.runnableForLanguage(VoiceLanguage.NL) { it == AsrModelSpec.WHISPER_TINY },
        )
        assertNull(
            "Dutch without its Whisper archive must use cloud transcription, not a half-ready recognizer",
            AsrModelSpec.runnableForLanguage(VoiceLanguage.NL) { false },
        )
    }
}
