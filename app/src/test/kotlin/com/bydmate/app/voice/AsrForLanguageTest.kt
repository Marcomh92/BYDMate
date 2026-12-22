package com.bydmate.app.voice

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrForLanguageTest {

    @Test
    fun `english checks v4 readiness without consulting v3 and downloads v4 only`() = runTest {
        val v3 = mockk<GigaAmModelManager>(relaxed = true)
        val v4 = mockk<GigaAmModelManager>(relaxed = true)
        every { v4.isReady() } returnsMany listOf(false, true)
        coEvery { v4.download(any()) } returns Result.success(Unit)
        val models = AsrModels { spec ->
            if (spec == AsrModelSpec.GIGAAM_V4_RU_EN) v4 else v3
        }

        assertFalse(recognitionReadyFor(VoiceLanguage.EN, models))
        assertTrue(recognitionReadyFor(VoiceLanguage.EN, models))
        verify(exactly = 0) { v3.isReady() }
        verify(exactly = 0) { v3.isVadReady() }

        val result = downloadRecognitionFor(VoiceLanguage.EN, models) { _: GigaAmModelManager.Phase, _: Int -> }

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { v4.download(any()) }
        coVerify(exactly = 0) { v3.download(any()) }
        coVerify(exactly = 0) { v3.downloadVad(any()) }
    }

    @Test
    fun `russian is ready when v4 or legacy v3 is ready and downloads v4 only`() = runTest {
        val v3 = mockk<GigaAmModelManager>(relaxed = true)
        val v4 = mockk<GigaAmModelManager>(relaxed = true)
        coEvery { v4.download(any()) } returns Result.success(Unit)
        val models = AsrModels { spec ->
            if (spec == AsrModelSpec.GIGAAM_V4_RU_EN) v4 else v3
        }

        every { v4.isReady() } returns false
        every { v3.isReady() } returns false
        assertFalse(recognitionReadyFor(VoiceLanguage.RU, models))

        every { v4.isReady() } returns false
        every { v3.isReady() } returns true
        assertTrue(recognitionReadyFor(VoiceLanguage.RU, models))

        every { v4.isReady() } returns true
        every { v3.isReady() } returns false
        assertTrue(recognitionReadyFor(VoiceLanguage.RU, models))

        val result = downloadRecognitionFor(VoiceLanguage.RU, models) { _: GigaAmModelManager.Phase, _: Int -> }

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { v4.download(any()) }
        coVerify(exactly = 0) { v3.download(any()) }
        coVerify(exactly = 0) { v3.downloadVad(any()) }
    }

    @Test
    fun `online-only language checks vad readiness and downloads vad only`() = runTest {
        val v3 = mockk<GigaAmModelManager>(relaxed = true)
        val v4 = mockk<GigaAmModelManager>(relaxed = true)
        every { v3.isVadReady() } returnsMany listOf(false, true)
        coEvery { v3.downloadVad(any()) } returns Result.success(Unit)
        val models = AsrModels { spec ->
            if (spec == AsrModelSpec.GIGAAM_V4_RU_EN) v4 else v3
        }

        assertFalse(recognitionReadyFor(VoiceLanguage.PL, models))
        assertTrue(recognitionReadyFor(VoiceLanguage.PL, models))
        verify(exactly = 0) { v3.isReady() }
        verify(exactly = 0) { v4.isReady() }

        val result = downloadRecognitionFor(VoiceLanguage.PL, models) { _: GigaAmModelManager.Phase, _: Int -> }

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { v3.downloadVad(any()) }
        coVerify(exactly = 0) { v3.download(any()) }
        coVerify(exactly = 0) { v4.download(any()) }
    }

    @Test
    fun `dutch is ready via parakeet or whitelisted tiny only and downloads parakeet only`() = runTest {
        val parakeet = mockk<GigaAmModelManager>(relaxed = true)
        val tiny = mockk<GigaAmModelManager>(relaxed = true)
        val vad = mockk<GigaAmModelManager>(relaxed = true)
        coEvery { parakeet.download(any()) } returns Result.success(Unit)
        val models = AsrModels { spec ->
            when (spec) {
                AsrModelSpec.PARAKEET_TDT_V3 -> parakeet
                AsrModelSpec.WHISPER_TINY -> tiny
                else -> vad
            }
        }

        // Parakeet ready: the NL auto baseline, VAD readiness is irrelevant.
        every { parakeet.isReady() } returns true
        every { vad.isVadReady() } returns false
        assertTrue(recognitionReadyFor(VoiceLanguage.NL, models))
        verify(exactly = 0) { tiny.isReady() }
        verify(exactly = 0) { vad.isVadReady() }

        // Tiny only: a legacy Whisper tiny install still counts as ready.
        every { parakeet.isReady() } returns false
        every { tiny.isReady() } returns true
        assertTrue(recognitionReadyFor(VoiceLanguage.NL, models))
        verify(exactly = 0) { vad.isVadReady() }

        val result = downloadRecognitionFor(VoiceLanguage.NL, models) { _: GigaAmModelManager.Phase, _: Int -> }

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { parakeet.download(any()) }
        coVerify(exactly = 0) { tiny.download(any()) }
        coVerify(exactly = 0) { vad.download(any()) }
        coVerify(exactly = 0) { vad.downloadVad(any()) }
    }

    @Test
    fun `dutch falls back to vad readiness when neither parakeet nor tiny is ready`() = runTest {
        val parakeet = mockk<GigaAmModelManager>(relaxed = true)
        val tiny = mockk<GigaAmModelManager>(relaxed = true)
        val vad = mockk<GigaAmModelManager>(relaxed = true)
        every { parakeet.isReady() } returns false
        every { tiny.isReady() } returns false
        every { vad.isVadReady() } returnsMany listOf(false, true)
        val models = AsrModels { spec ->
            when (spec) {
                AsrModelSpec.PARAKEET_TDT_V3 -> parakeet
                AsrModelSpec.WHISPER_TINY -> tiny
                else -> vad
            }
        }

        assertFalse(recognitionReadyFor(VoiceLanguage.NL, models))
        assertTrue(recognitionReadyFor(VoiceLanguage.NL, models))
    }
}
