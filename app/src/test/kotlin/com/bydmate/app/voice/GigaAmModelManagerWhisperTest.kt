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
