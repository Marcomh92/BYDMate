package com.bydmate.app.voice

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * sherpa recognizer-config selection for [GigaAmModelManager] specs: the Whisper branch must name
 * the tiny int8 pair, the Dutch decoder language and the transcribe task, while the GigaAM
 * specs stay on the nemo branch. Path identity uses [File.name] so this stays green on Windows.
 * Pure config construction — no JNI recognizer is created.
 */
class GigaAmAsrEngineConfigTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun manager(spec: AsrModelSpec): GigaAmModelManager {
        val filesDir = tmp.newFolder()
        val ctx = mockk<Context>()
        every { ctx.filesDir } returns filesDir
        every { ctx.cacheDir } returns filesDir
        return GigaAmModelManager(ctx, OkHttpClient(), usableSpace = { Long.MAX_VALUE }, spec = spec)
    }

    @Test
    fun `whisper branch selects the tiny pair, Dutch language, and transcribe task`() {
        val config = sherpaModelConfig(manager(AsrModelSpec.WHISPER_TINY))

        assertEquals("tiny-encoder.int8.onnx", File(config.whisper.encoder).name)
        assertEquals("tiny-decoder.int8.onnx", File(config.whisper.decoder).name)
        assertEquals("nl", config.whisper.language)
        assertEquals("transcribe", config.whisper.task)
        assertEquals("tiny-tokens.txt", File(config.tokens).name)
        assertTrue("the nemo branch must stay unselected", config.nemo.model.isEmpty())
        assertTrue("the canary branch must stay unselected", config.canary.encoder.isEmpty())
    }

    @Test
    fun `v3 manager still selects the nemo branch`() {
        val config = sherpaModelConfig(manager(AsrModelSpec.GIGAAM_V3_RU))

        assertEquals("model.int8.onnx", File(config.nemo.model).name)
        assertEquals("tokens.txt", File(config.tokens).name)
        assertTrue("the whisper branch must stay unselected", config.whisper.encoder.isEmpty())
        assertTrue("the canary branch must stay unselected", config.canary.encoder.isEmpty())
        assertTrue("the transducer branch must stay unselected", config.transducer.encoder.isEmpty())
    }

    @Test
    fun `parakeet branch selects the transducer trio with nemo_transducer model type`() {
        val config = sherpaModelConfig(manager(AsrModelSpec.PARAKEET_TDT_V3))

        assertEquals("encoder.int8.onnx", File(config.transducer.encoder).name)
        assertEquals("decoder.int8.onnx", File(config.transducer.decoder).name)
        assertEquals("joiner.int8.onnx", File(config.transducer.joiner).name)
        assertEquals("nemo_transducer", config.modelType)
        assertEquals("tokens.txt", File(config.tokens).name)
        assertTrue("the whisper branch must stay unselected", config.whisper.encoder.isEmpty())
        assertTrue("the canary branch must stay unselected", config.canary.encoder.isEmpty())
        assertTrue("the nemo branch must stay unselected", config.nemo.model.isEmpty())
    }

    @Test
    fun `whisper turbo branch selects the turbo pair with Dutch language`() {
        val config = sherpaModelConfig(manager(AsrModelSpec.WHISPER_LARGE_V3_TURBO))

        assertEquals("turbo-encoder.int8.onnx", File(config.whisper.encoder).name)
        assertEquals("turbo-decoder.int8.onnx", File(config.whisper.decoder).name)
        assertEquals("nl", config.whisper.language)
        assertEquals("transcribe", config.whisper.task)
        assertEquals("turbo-tokens.txt", File(config.tokens).name)
        assertTrue("the transducer branch must stay unselected", config.transducer.encoder.isEmpty())
    }

    @Test
    fun `canary branch selects encoder decoder with Spanish src and tgt`() {
        val config = sherpaModelConfig(manager(AsrModelSpec.CANARY_ES))

        assertEquals("encoder.int8.onnx", File(config.canary.encoder).name)
        assertEquals("decoder.int8.onnx", File(config.canary.decoder).name)
        assertEquals("es", config.canary.srcLang)
        assertEquals("es", config.canary.tgtLang)
        assertEquals("tokens.txt", File(config.tokens).name)
        assertTrue("the transducer branch must stay unselected", config.transducer.encoder.isEmpty())
    }
}
