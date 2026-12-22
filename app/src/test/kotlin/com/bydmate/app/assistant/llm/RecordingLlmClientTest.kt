package com.bydmate.app.assistant.llm

import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.LlmRoundCapture
import com.bydmate.app.assistant.core.LlmRoundSink
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** RecordingLlmClient transparency: identical stream, capture contents, errors, cancellation. */
class RecordingLlmClientTest {

    private fun request(sessionId: String?): LlmRequest =
        LlmRequest(messages = listOf(LlmMessage.User("hi")), sessionId = sessionId)

    private fun recording(
        flow: Flow<LlmEvent>,
        sink: LlmRoundSink,
        clock: () -> Long = { 1000L },
    ): RecordingLlmClient {
        val delegate = mockk<LlmClient>()
        every { delegate.stream(any()) } returns flow
        return RecordingLlmClient(delegate, sink, clock = clock, wallClock = { 5000L })
    }

    @Test
    fun `stream re-emits every event unchanged and captures text usage route and reasoning`() = runTest {
        val details = JSONArray()
            .put(JSONObject().put("text", "thinking 06 12345678").put("data", "BLOBSECRET"))
            .put(JSONObject().put("text", "").put("summary", "fallback summary"))
        val metadata = LlmProviderMetadata(
            route = LlmRoute("conn-a", "model-a"),
            messageFields = JSONObject().put("reasoning_details", details),
            upstream = "provider-x",
        )
        val expected = listOf<LlmEvent>(
            LlmEvent.TextDelta("Hel"),
            LlmEvent.TextDelta("lo"),
            LlmEvent.ToolCallsComplete(listOf(LlmToolCall("call-1", "weather", "{}"))),
            LlmEvent.Usage(LlmUsage(promptTokens = 10, completionTokens = 3, cachedTokens = 4)),
            LlmEvent.Finish(finishReason = "stop", metadata = metadata),
        )
        val captures = mutableListOf<LlmRoundCapture>()
        var tick = 0L
        val client = recording(flowOf(*expected.toTypedArray()), LlmRoundSink { captures += it }) { tick += 250L; tick }

        val events = client.stream(request("s1")).toList()

        assertEquals(expected, events)
        val capture = captures.single()
        assertEquals("s1", capture.sessionId)
        assertEquals(5000L, capture.atWallMs)
        assertEquals("Hello", capture.text)
        assertEquals(250L, capture.ttftMs)
        assertEquals(500L, capture.durationMs)
        assertEquals(10, capture.promptTokens)
        assertEquals(3, capture.completionTokens)
        assertEquals(4, capture.cachedTokens)
        assertEquals("stop", capture.finishReason)
        assertEquals(LlmRoute("conn-a", "model-a"), capture.route)
        assertEquals("provider-x", capture.upstream)
        assertTrue(capture.metadataBytes > 0)
        assertEquals(listOf("thinking <phone>", "fallback summary"), capture.reasoning)
        assertTrue(capture.reasoningRedacted)
        assertFalse(capture.reasoning.joinToString(" ").contains("BLOBSECRET"))
        assertNull(capture.failure)
    }

    @Test
    fun `rounds without a session id stream unchanged and are not reported`() = runTest {
        val expected = listOf<LlmEvent>(LlmEvent.TextDelta("hi"), LlmEvent.Finish("stop"))
        val captures = mutableListOf<LlmRoundCapture>()
        val client = recording(flowOf(*expected.toTypedArray()), LlmRoundSink { captures += it })

        assertEquals(expected, client.stream(request(null)).toList())
        assertTrue(captures.isEmpty())
    }

    @Test
    fun `an HTTP failure is captured with its body and the same error is rethrown`() = runTest {
        val error = LlmError.Http(429, body = "{\"error\":{\"message\":\"slow down api_key=supersecret\"}}")
        val captures = mutableListOf<LlmRoundCapture>()
        val client = recording(
            flow {
                emit(LlmEvent.TextDelta("partial"))
                throw error
            },
            LlmRoundSink { captures += it },
        )
        val received = mutableListOf<LlmEvent>()
        var thrown: Throwable? = null
        try {
            client.stream(request("s1")).collect { received += it }
        } catch (caught: LlmError.Http) {
            thrown = caught
        }

        assertSame(error, thrown)
        assertEquals(listOf(LlmEvent.TextDelta("partial")), received)
        val capture = captures.single()
        assertEquals(AssistantFailure.RATE_LIMIT, capture.failure)
        assertEquals("Http", capture.errorKind)
        assertEquals("partial", capture.text)
        assertEquals(error.body, capture.httpBody)
        assertFalse(checkNotNull(capture.httpBody).contains("supersecret"))
    }

    @Test
    fun `a transport error message is sanitized mapped and rethrown unchanged`() = runTest {
        val error = IOException("dial 06 12345678 failed")
        val captures = mutableListOf<LlmRoundCapture>()
        val client = recording(flow { throw error }, LlmRoundSink { captures += it })
        var thrown: Throwable? = null
        try {
            client.stream(request("s1")).toList()
        } catch (caught: IOException) {
            thrown = caught
        }

        assertSame(error, thrown)
        val capture = captures.single()
        assertEquals(AssistantFailure.INTERNAL_ERROR, capture.failure)
        assertEquals("IOException", capture.errorKind)
        assertFalse(checkNotNull(capture.errorMessage).contains("12345678"))
        assertTrue(capture.errorMessageRedacted)

        val blankCaptures = mutableListOf<LlmRoundCapture>()
        val blankClient = recording(flow { throw IOException("   ") }, LlmRoundSink { blankCaptures += it })
        var blankThrown: Throwable? = null
        try {
            blankClient.stream(request("s1")).toList()
        } catch (caught: IOException) {
            blankThrown = caught
        }
        assertEquals("   ", blankThrown?.message)
        val blankCapture = blankCaptures.single()
        assertEquals(AssistantFailure.INTERNAL_ERROR.key, blankCapture.errorMessage)
        assertFalse(blankCapture.errorMessageRedacted)
    }

    @Test
    fun `cancelling the collector cancels the delegate and reports no round`() = runTest {
        val entered = CompletableDeferred<Unit>()
        var cancelled = false
        val delegateFlow = flow {
            emit(LlmEvent.TextDelta("hi"))
            entered.complete(Unit)
            try {
                awaitCancellation()
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            }
        }
        val captures = mutableListOf<LlmRoundCapture>()
        val client = recording(delegateFlow, LlmRoundSink { captures += it })

        val job = async { client.stream(request("s1")).toList() }
        entered.await()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(cancelled)
        assertTrue(captures.isEmpty())
    }

    @Test
    fun `a throwing sink never breaks the stream or masks the original error`() = runTest {
        val expected = listOf<LlmEvent>(LlmEvent.TextDelta("hi"), LlmEvent.Finish("stop"))
        val brokenSink = LlmRoundSink { throw IllegalStateException("sink boom") }
        val client = recording(flowOf(*expected.toTypedArray()), brokenSink)
        assertEquals(expected, client.stream(request("s1")).toList())

        val error = IOException("network down")
        val failing = recording(flow { throw error }, brokenSink)
        var thrown: Throwable? = null
        try {
            failing.stream(request("s1")).toList()
        } catch (caught: IOException) {
            thrown = caught
        }
        assertSame(error, thrown)
    }

    @Test
    fun `stripOnCommit delegates to the wrapped client unchanged`() {
        val delegate = mockk<LlmClient>()
        val stripped = LlmMessage.Assistant(content = "stripped")
        every { delegate.stripOnCommit(any()) } returns stripped
        val client = RecordingLlmClient(delegate)
        val message = LlmMessage.Assistant(content = "original")

        assertSame(stripped, client.stripOnCommit(message))
        verify(exactly = 1) { delegate.stripOnCommit(message) }
    }

    @Test
    fun `stream captures native reasoning shapes masked and never records opaque blobs`() = runTest {
        val thinking = JSONArray()
            .put(
                JSONObject().put("type", "thinking").put("thinking", "native 06 12345678")
                    .put("signature", "SIGSECRET"),
            )
            .put(JSONObject().put("type", "redacted_thinking").put("data", "DATASECRET"))
        val parts = JSONArray()
            .put(JSONObject().put("thought", true).put("text", "gemini thought"))
            .put(JSONObject().put("thoughtSignature", "GSIGSECRET").put("text", "normal answer"))
        val metadata = LlmProviderMetadata(
            route = LlmRoute("conn-a", "model-a"),
            messageFields = JSONObject()
                .put(MessagesCodec.KEY_THINKING, thinking)
                .put(GeminiCodec.KEY_PARTS, parts),
        )
        val expected = listOf<LlmEvent>(
            LlmEvent.TextDelta("answer"),
            LlmEvent.Finish(finishReason = "stop", metadata = metadata),
        )
        val captures = mutableListOf<LlmRoundCapture>()
        val client = recording(flowOf(*expected.toTypedArray()), LlmRoundSink { captures += it })

        val events = client.stream(request("s1")).toList()

        assertEquals(expected, events)
        val capture = captures.single()
        assertEquals(listOf("native <phone>", "gemini thought"), capture.reasoning)
        assertTrue(capture.reasoningRedacted)
        val joined = capture.reasoning.joinToString(" ")
        assertFalse(joined.contains("12345678"))
        assertFalse(joined.contains("SECRET"))
        assertFalse(joined.contains("normal answer"))
    }

    @Test
    fun `a stream without finish still reports the observed round`() = runTest {
        val captures = mutableListOf<LlmRoundCapture>()
        val client = recording(flowOf(LlmEvent.TextDelta("only")), LlmRoundSink { captures += it })

        assertEquals(listOf(LlmEvent.TextDelta("only")), client.stream(request("s1")).toList())
        val capture = captures.single()
        assertEquals("only", capture.text)
        assertNull(capture.finishReason)
        assertNull(capture.failure)
        assertNull(capture.errorKind)
    }
}
