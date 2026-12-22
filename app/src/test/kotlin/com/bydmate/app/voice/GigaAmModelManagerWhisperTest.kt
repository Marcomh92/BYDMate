package com.bydmate.app.voice

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * On-device Whisper file contract: the manager must resolve the tiny int8 pair, the matching
 * tokens file and the Dutch decoder language (contract clause 5, third sentence). File identity
 * uses [File.name] comparisons, never forward-slash `endsWith`, so this stays green on Windows.
 */
class GigaAmModelManagerWhisperTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun whisperManager(filesDir: File): GigaAmModelManager {
        val ctx = mockk<Context>()
        every { ctx.filesDir } returns filesDir
        every { ctx.cacheDir } returns filesDir
        return GigaAmModelManager(
            ctx,
            OkHttpClient(),
            usableSpace = { Long.MAX_VALUE },
            spec = AsrModelSpec.WHISPER_TINY,
        )
    }

    @Test
    fun `whisper paths resolve to the tiny int8 pair, its tokens file, and the Dutch language`() {
        val manager = whisperManager(tmp.newFolder())

        assertEquals("tiny-encoder.int8.onnx", File(manager.encoderPath()).name)
        assertEquals("tiny-decoder.int8.onnx", File(manager.decoderPath()).name)
        assertEquals("tiny-tokens.txt", File(manager.tokensPath()).name)
        assertEquals("whisper-tiny", requireNotNull(File(manager.encoderPath()).parentFile).name)
        assertTrue(manager.isWhisper())
        assertEquals("nl", manager.whisperLanguage())
    }

    @Test
    fun `whisper model is ready only once the exact tiny trio is on disk`() {
        val manager = whisperManager(tmp.newFolder())
        assertFalse(manager.isModelReady())

        val dir = requireNotNull(File(manager.encoderPath()).parentFile)
        dir.mkdirs()
        File(dir, "tiny-encoder.int8.onnx").writeBytes(ByteArray(16))
        File(dir, "tiny-decoder.int8.onnx").writeBytes(ByteArray(16))
        File(dir, "tiny-tokens.txt").writeBytes(ByteArray(16))

        assertTrue(
            "the exact tiny file names must satisfy isModelComplete",
            manager.isModelReady(),
        )
    }

    private fun managerFor(spec: AsrModelSpec, filesDir: File): GigaAmModelManager {
        val ctx = mockk<Context>()
        every { ctx.filesDir } returns filesDir
        every { ctx.cacheDir } returns filesDir
        return GigaAmModelManager(ctx, OkHttpClient(), usableSpace = { Long.MAX_VALUE }, spec = spec)
    }

    @Test
    fun `whisper turbo paths resolve to the turbo pair and Dutch language`() {
        val manager = managerFor(AsrModelSpec.WHISPER_LARGE_V3_TURBO, tmp.newFolder())

        assertEquals("turbo-encoder.int8.onnx", File(manager.encoderPath()).name)
        assertEquals("turbo-decoder.int8.onnx", File(manager.decoderPath()).name)
        assertEquals("turbo-tokens.txt", File(manager.tokensPath()).name)
        assertEquals("whisper-turbo", requireNotNull(File(manager.encoderPath()).parentFile).name)
        assertTrue(manager.isWhisper())
        assertFalse(manager.isTransducer())
        assertEquals("nl", manager.whisperLanguage())
    }

    @Test
    fun `whisper turbo model is ready only once the exact turbo trio is on disk`() {
        val manager = managerFor(AsrModelSpec.WHISPER_LARGE_V3_TURBO, tmp.newFolder())
        assertFalse(manager.isModelReady())

        val dir = requireNotNull(File(manager.encoderPath()).parentFile)
        dir.mkdirs()
        File(dir, "tiny-encoder.int8.onnx").writeBytes(ByteArray(16))
        File(dir, "tiny-decoder.int8.onnx").writeBytes(ByteArray(16))
        File(dir, "tiny-tokens.txt").writeBytes(ByteArray(16))
        assertFalse("tiny file names must not satisfy a turbo install", manager.isModelReady())

        File(dir, "turbo-encoder.int8.onnx").writeBytes(ByteArray(16))
        File(dir, "turbo-decoder.int8.onnx").writeBytes(ByteArray(16))
        File(dir, "turbo-tokens.txt").writeBytes(ByteArray(16))
        assertTrue(manager.isModelReady())
    }

    @Test
    fun `parakeet paths resolve to encoder decoder joiner tokens and nemo_transducer type`() {
        val manager = managerFor(AsrModelSpec.PARAKEET_TDT_V3, tmp.newFolder())

        assertEquals("encoder.int8.onnx", File(manager.encoderPath()).name)
        assertEquals("decoder.int8.onnx", File(manager.decoderPath()).name)
        assertEquals("joiner.int8.onnx", File(manager.joinerPath()).name)
        assertEquals("tokens.txt", File(manager.tokensPath()).name)
        assertEquals("parakeet-tdt-v3", requireNotNull(File(manager.joinerPath()).parentFile).name)
        assertTrue(manager.isTransducer())
        assertFalse(manager.isWhisper())
        assertFalse(manager.isCanary())
        assertEquals("nemo_transducer", manager.transducerModelType())
    }

    @Test
    fun `parakeet model is ready only once the exact quartet including joiner is on disk`() {
        val manager = managerFor(AsrModelSpec.PARAKEET_TDT_V3, tmp.newFolder())
        val dir = requireNotNull(File(manager.joinerPath()).parentFile)
        dir.mkdirs()
        File(dir, "encoder.int8.onnx").writeBytes(ByteArray(16))
        File(dir, "decoder.int8.onnx").writeBytes(ByteArray(16))
        File(dir, "tokens.txt").writeBytes(ByteArray(16))
        assertFalse("a transducer without its joiner must never read as complete", manager.isModelReady())

        File(dir, "joiner.int8.onnx").writeBytes(ByteArray(16))
        assertTrue(manager.isModelReady())
    }

    @Test
    fun `whisper model stays not-ready when the gigaam file names sit in its dir instead`() {
        val manager = whisperManager(tmp.newFolder())

        val dir = requireNotNull(File(manager.encoderPath()).parentFile)
        dir.mkdirs()
        File(dir, "model.int8.onnx").writeBytes(ByteArray(16))
        File(dir, "tokens.txt").writeBytes(ByteArray(16))

        assertFalse(
            "a file-name slip must never read as a complete Whisper model",
            manager.isModelReady(),
        )
    }
}
