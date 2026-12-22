package com.bydmate.app.voice.online

import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.TtsGender
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Pins the MiniMax official-stream edge contract: status 2, partial and broken streams (A7). */
class MiniMaxStreamingEdgeTest {

    private lateinit var official: MockWebServer
    private val settings = mockk<SettingsRepository>()
    private lateinit var backend: MiniMaxTtsBackend

    @Before fun setUp() {
        official = MockWebServer(); official.start()
        coEvery { settings.getString(SettingsRepository.KEY_MINIMAX_TTS_KEY, "") } returns "mm-test-key"
        coEvery { settings.getString(SettingsRepository.KEY_MINIMAX_TTS_PROVIDER, "official") } returns "official"
        backend = MiniMaxTtsBackend(
            http = OkHttpClient(),
            settingsRepository = settings,
            officialBaseUrl = official.url("/").toString().trimEnd('/'),
            falBaseUrl = official.url("/").toString().trimEnd('/'),
            replicateBaseUrl = official.url("/").toString().trimEnd('/'),
        )
    }

    @After fun tearDown() { official.shutdown() }

    private fun pcm16(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            .apply { values.forEach { putShort(it.toShort()) } }.array()

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun sseEvent(audioHex: String, status: Int = 1, statusCode: Int = 0, statusMsg: String = "") =
        "data: " + JSONObject().apply {
            put("data", JSONObject().put("audio", audioHex).put("status", status))
            put("base_resp", JSONObject().put("status_code", statusCode).put("status_msg", statusMsg))
        } + "\n\n"

    private fun sse(vararg events: String) =
        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(events.joinToString(""))

    private suspend fun collectStream(text: String = "privet"): List<SpeechChunk> {
        val chunks = mutableListOf<SpeechChunk>()
        backend.bind(TtsGender.MALE).synthesizeStream(SpeechRequest(text, messageId = 4), SpeechChunkSink { chunks += it })
        return chunks
    }

    @Test
    fun `a status-2 event after audio ends the stream cleanly`() = runTest {
        official.enqueue(
            sse(
                sseEvent(hex(pcm16(1000, -1000))),
                sseEvent("", status = 2),
            ),
        )
        val chunks = collectStream()
        assertEquals(1, chunks.size)
        assertEquals(4, chunks[0].messageId)
        assertEquals(0, chunks[0].chunkIndex)
        assertEquals(24_000, chunks[0].sampleRate)
        assertTrue(chunks[0].samples.isNotEmpty())
        assertEquals(listOf(1000 / 32_768f, -1000 / 32_768f), chunks[0].samples.toList())
    }

    @Test
    fun `audio after the status-2 marker is never emitted`() = runTest {
        official.enqueue(
            sse(
                sseEvent(hex(pcm16(1000))),
                sseEvent("", status = 2),
                sseEvent(hex(pcm16(2000))),
            ),
        )
        val chunks = collectStream()
        assertEquals(1, chunks.size)
        assertEquals(listOf(1000 / 32_768f), chunks[0].samples.toList())
    }

    @Test
    fun `events without audio payloads are skipped, not emitted`() = runTest {
        official.enqueue(
            sse(
                // Heartbeat-style event: status only, no hex.
                "data: " + JSONObject().apply {
                    put("data", JSONObject().put("status", 1))
                    put("base_resp", JSONObject().put("status_code", 0).put("status_msg", ""))
                } + "\n\n",
                sseEvent(hex(pcm16(1000))),
                sseEvent("", status = 2),
            ),
        )
        val chunks = collectStream()
        assertEquals(1, chunks.size)
        assertEquals(listOf(1000 / 32_768f), chunks[0].samples.toList())
    }

    @Test
    fun `an empty audio hex on a non-terminal event contributes no chunk`() = runTest {
        official.enqueue(
            sse(
                sseEvent(""),
                sseEvent(hex(pcm16(500))),
                sseEvent("", status = 2),
            ),
        )
        val chunks = collectStream()
        assertEquals(1, chunks.size)
        assertEquals(listOf(500 / 32_768f), chunks[0].samples.toList())
    }

    @Test
    fun `a truncated SSE event fails with IOException instead of hanging`() = runTest {
        // parseJson wraps the malformed event as IOException, like every other backend
        // failure, so the router's queue ends on the error path too.
        official.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: {\"data\": {\"audi\n\n"),
        )
        try {
            collectStream()
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("malformed stream event"))
        }
    }

    @Test
    fun `EOF after audio but before status 2 is a truncated-stream failure`() = runTest {
        official.enqueue(sse(sseEvent(hex(pcm16(1000, -1000)))))
        val chunks = mutableListOf<SpeechChunk>()
        try {
            backend.bind(TtsGender.MALE).synthesizeStream(
                SpeechRequest("privet", messageId = 4),
                SpeechChunkSink { chunks += it },
            )
            fail("expected synthesizeStream to throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("before synthesis completed"))
        }
        // The audio that did arrive was still delivered before the failure.
        assertEquals(1, chunks.size)
        assertEquals(listOf(1000 / 32_768f, -1000 / 32_768f), chunks[0].samples.toList())
    }
}
