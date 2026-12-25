package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.llm.LlmUsage
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.tools.ToolCall
import com.bydmate.app.assistant.tools.ToolFrameworkStatus
import com.bydmate.app.assistant.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

/** Recorder turn building: sanitized inputs/outputs, tools, reasoning, rounds, errors and Stage data. */
class SessionTranscriptRecorderTest {

    private fun store(): SessionTranscriptStore =
        SessionTranscriptStore(file = null, executor = Executor { it.run() })

    private fun output(reply: String?, turnId: Long? = 42L): TurnOutput =
        TurnOutput.cancelled(TurnOrigin.VOICE).copy(
            turnId = turnId,
            outcome = TurnOutcome.COMPLETED,
            finalReply = reply,
        )

    private fun capture(sessionId: String, text: String = ""): LlmRoundCapture =
        LlmRoundCapture(sessionId = sessionId, atWallMs = 1500L, text = text)

    @Test
    fun `onTurn stores a sanitized turn in the explicit chain`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })

        recorder.onRoundCaptured(capture(""))
        assertTrue(store.current().isEmpty())

        recorder.onTurn(TurnInput.voice("bel 06 12345678 nu"), output("all good"), "s1", "c1")

        val chain = checkNotNull(store.getChain("c1"))
        assertEquals(listOf("s1"), chain.sessionIds)
        assertEquals(TurnOrigin.VOICE, chain.origin)
        assertFalse(chain.finalized)
        val turn = chain.turns.single()
        assertEquals("42", turn.turnId)
        assertEquals("completed", turn.outcome)
        assertTrue(turn.input.text.contains("<phone>"))
        assertFalse(turn.input.text.contains("12345678"))
        assertTrue(turn.input.redacted)
        assertTrue(turn.redacted)
        assertEquals("utterance", turn.input.kind)
        assertEquals("all good", turn.llmOutput.text)
    }

    @Test
    fun `onTurn falls back to the session id then the active chain then a local chain id`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })

        recorder.onTurn(TurnInput.voice("hi"), output("one"), "sX", "")
        assertNotNull(store.getChain("sX"))

        recorder.onTurn(TurnInput.voice("hi again"), output("two"), "", "")
        val active = checkNotNull(store.getChain("sX"))
        assertEquals(2, active.turns.size)
        assertFalse(active.finalized)
        assertNull(store.getChain("local-5000"))

        val freshStore = store()
        val fresh = SessionTranscriptRecorder(freshStore, clock = { 5000L })
        fresh.onTurn(TurnInput.voice("hi"), output("three"), "", "")
        assertNotNull(freshStore.getChain("local-5000"))

        fresh.onUserLine("bel 06 12345678")
        fresh.onUserLine("call 06 87654321")
        fresh.onTurn(TurnInput.voice("   "), output("four"), "", "")
        val filled = checkNotNull(freshStore.getChain("local-5000")).turns.last()
        assertEquals("call <phone>", filled.input.text)
        assertTrue(filled.input.redacted)

        fresh.onTurn(TurnInput.voice(""), output("five"), "", "")
        assertEquals("", checkNotNull(freshStore.getChain("local-5000")).turns.last().input.text)
    }

    @Test
    fun `tools redact contact arguments keep errorKind and dedupe pending failures`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        val pendingCall = ToolCall("call-9", "call", "{\"phone\":\"06 12345678\"}")
        recorder.onToolFailure("s1", pendingCall, ToolResult.fail(ToolFrameworkStatus.TIMEOUT))
        recorder.onToolFailure(
            "s1",
            ToolCall("call-ok", "weather", "{}"),
            ToolResult.ok(ToolFrameworkStatus.TIMEOUT),
        )

        val outcomes = listOf(
            TurnToolOutcome("call-9", "call", "{\"phone\":\"06 12345678\"}", "timeout", false, false, "{}", 10L),
            TurnToolOutcome("call-2", "Call", "{\"phone\":\"06 12345678\"}", "failed", false, false, "{}", 5L),
            TurnToolOutcome("c3", "place_details", "{}", "found", true, false, "{\"address\":\"Kerkstraat 12\"}", 7L),
        )
        recorder.onTurn(TurnInput.voice("hi"), output("done").copy(toolOutcomes = outcomes), "s1", "c1")

        val tools = checkNotNull(store.getChain("c1")).turns.single().tools
        assertEquals(3, tools.size)
        assertFalse(tools.any { it.callId == "call-ok" })
        // D-9: `call` is PHONE-origin, so its arguments store as the omitted marker + length.
        assertEquals("${PhoneContentPolicy.OMITTED}, ${pendingCall.argumentsJson.length} chars", tools.first { it.callId == "call-9" }.argumentsJson)
        assertEquals("timeout", tools.first { it.callId == "call-9" }.errorKind)
        assertTrue(tools.first { it.callId == "call-9" }.redacted)
        assertTrue(tools.first { it.callId == "call-2" }.argumentsJson.startsWith(PhoneContentPolicy.OMITTED))
        assertNull(tools.first { it.callId == "c3" }.errorKind)
        assertFalse(tools.first { it.callId == "c3" }.resultJson.contains("Kerkstraat"))
        assertEquals(22L, tools.sumOf { it.durationMs })

        val traceStore = store()
        val traceRecorder = SessionTranscriptRecorder(traceStore, clock = { 5000L })
        val trace = TurnTrace(origin = ActionOrigin.VOICE, turnId = 7L)
        trace.toolFinished("call", "{\"phone\":\"06 12345678\"}", "calling", true, startedAtMs = 1000L, atMs = 1100L)
        traceRecorder.onTurn(TurnInput.voice("hi"), output("done", 7L).copy(trace = trace), "s1", "c1")
        val traceTool = checkNotNull(traceStore.getChain("c1")).turns.single().tools.single()
        assertTrue(traceTool.argumentsJson.startsWith(PhoneContentPolicy.OMITTED))
        assertTrue(traceTool.redacted)
        assertNull(traceTool.errorKind)
    }

    @Test
    fun `a card is stored for a car turn and omitted for a turn with phone content`() {
        val card = TurnToolOutcome("c1", "show_info", "{\"title\":\"Dr. Jansen\"}", "staged", true, false, "{\"ok\":true}", 1L)
        fun stored(output: TurnOutput): TranscriptTurn {
            val store = store()
            SessionTranscriptRecorder(store, clock = { 5000L }).onTurn(TurnInput.voice("hi"), output, "s1", "c1")
            return checkNotNull(store.getChain("c1")).turns.single()
        }

        val car = stored(output("Shown.").copy(toolOutcomes = listOf(card)))
        assertEquals("Shown.", car.llmOutput.text)
        assertTrue(car.tools.single().argumentsJson.contains("Jansen"))

        val calendar = TurnToolOutcome("c0", "calendar", "{}", "events", true, false, "{\"events\":[]}", 1L)
        val withPhone = listOf(
            output("Shown.").copy(toolOutcomes = listOf(calendar, card)),
            output("Shown.").copy(toolOutcomes = listOf(card), contentOrigin = ContentOrigin.PHONE),
        )
        withPhone.map(::stored).forEach { turn ->
            assertEquals(PhoneContentPolicy.OMITTED, turn.llmOutput.text)
            assertFalse("$turn", turn.toString().contains("Jansen"))
        }
    }

    @Test
    fun `reasoning is sanitized and blank-stripped and the final reply wins over streamed text`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        val trace = TurnTrace(origin = ActionOrigin.VOICE, turnId = 42L)
        trace.unspoken("draft 06 12345678 text", "tool_call")

        val round = capture("s1", text = "streamed text").copy(
            reasoning = listOf("thinking about 06 12345678", "", "   "),
            reasoningRedacted = true,
        )
        recorder.onRoundCaptured(round)
        recorder.onTurn(TurnInput.voice("hi"), output(null).copy(trace = trace), "s1", "c1")

        val first = checkNotNull(store.getChain("c1")).turns.single()
        assertEquals("streamed text", first.llmOutput.text)
        assertEquals(listOf("thinking about <phone>"), first.llmOutput.reasoning)
        // Unspoken text passes TurnTrace.sanitize, which masks numbers via
        // ContextSanitizer.maskPhoneNumbers ("number ending <last4>"); captured reasoning
        // passes the transcript sanitizer instead and keeps the <phone> mark above.
        assertEquals(listOf("draft number ending 5678 text"), first.llmOutput.unspoken)
        assertTrue(first.llmOutput.redacted)

        recorder.onRoundCaptured(capture("s1", text = "other streamed"))
        recorder.onTurn(TurnInput.voice("hi"), output("final spoken"), "s1", "c1")
        val second = checkNotNull(store.getChain("c1")).turns.last()
        assertEquals("final spoken", second.llmOutput.text)
    }

    @Test
    fun `captured and trace-only rounds merge by index with failure errorKind and redacted httpBody`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        val trace = TurnTrace(origin = ActionOrigin.VOICE, turnId = 42L)
        trace.turnStarted(atMs = 1000L)
        trace.roundStarted(atMs = 1000L)
        trace.roundTextDelta(atMs = 1100L)
        trace.roundFinished(usage = LlmUsage(10, 3, 4), finishReason = "stop", atMs = 1200L)
        trace.roundStarted(atMs = 1300L)
        trace.roundFailed(AssistantFailure.HARD_DEADLINE, atMs = 2000L, httpBody = "deadline at 06 12345678")

        recorder.onRoundCaptured(
            capture("s1").copy(
                ttftMs = null,
                promptTokens = 10,
                completionTokens = 3,
                failure = AssistantFailure.BAD_REQUEST,
                errorKind = "SocketTimeoutException",
                errorMessage = "dial 06 12345678 failed",
                errorMessageRedacted = true,
            ),
        )
        recorder.onTurn(TurnInput.voice("hi"), output(null).copy(trace = trace), "s1", "c1")

        val turn = checkNotNull(store.getChain("c1")).turns.single()
        assertEquals(listOf(1, 2), turn.rounds.map { it.index })
        assertEquals(100L, turn.rounds[0].ttftMs)
        assertEquals(AssistantFailure.BAD_REQUEST, turn.rounds[0].failure)
        assertEquals(AssistantFailure.HARD_DEADLINE, turn.rounds[1].failure)
        assertEquals(700L, turn.rounds[1].durationMs)
        assertFalse(checkNotNull(turn.rounds[1].httpBody).contains("12345678"))

        assertEquals(2, turn.errors.size)
        val firstError = turn.errors.first()
        assertEquals("llm", firstError.kind)
        assertEquals("SocketTimeoutException", firstError.errorKind)
        assertEquals(AssistantFailure.BAD_REQUEST, firstError.failure)
        assertFalse(firstError.message.contains("12345678"))
        assertTrue(firstError.redacted)
        val secondError = turn.errors.last()
        assertEquals(AssistantFailure.HARD_DEADLINE, secondError.failure)
        assertEquals("hard_deadline", secondError.message)
        assertNull(secondError.errorKind)
    }

    @Test
    fun `pending errors and tool failures are consumed once and the turn failure is recorded`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onError("s1", "tts", "audio 06 12345678 failed", AssistantFailure.INTERRUPTED)
        recorder.onToolFailure(
            "s1",
            ToolCall("call-1", "call", "{\"phone\":\"06 12345678\"}"),
            ToolResult.fail(ToolFrameworkStatus.TIMEOUT),
        )
        val outcome = TurnToolOutcome("call-1", "call", "{}", "timeout", false, false, "{}", 1L)
        val failing = output(null).copy(outcome = TurnOutcome.FAILED, failure = AssistantFailure.TIMEOUT, toolOutcomes = listOf(outcome))
        recorder.onTurn(TurnInput.voice("hi"), failing, "s1", "c1")

        val first = checkNotNull(store.getChain("c1")).turns.single()
        assertEquals(setOf("tts", "tool", "turn"), first.errors.map { it.kind }.toSet())
        assertTrue(first.errors.any { it.kind == "tts" && it.failure == AssistantFailure.INTERRUPTED })
        assertFalse(first.errors.first { it.kind == "tts" }.message.contains("12345678"))
        assertTrue(first.errors.any { it.kind == "tool" })
        assertEquals("timeout", first.errors.first { it.kind == "turn" }.message)
        assertEquals(AssistantFailure.TIMEOUT, first.errors.first { it.kind == "turn" }.failure)

        recorder.onTurn(TurnInput.voice("hi"), output("again"), "s1", "c1")
        val second = checkNotNull(store.getChain("c1")).turns.last()
        assertTrue(second.errors.isEmpty())
        assertTrue(second.tools.isEmpty())
    }

    @Test
    fun `reply lines land on the active turn and stage traces map by turn id`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.voice("hi"), output("reply"), "s1", "c1")
        recorder.onDisplayedLine("shown 06 12345678")
        recorder.onSpokenLine("spoken plain")

        var turn = checkNotNull(store.getChain("c1")).turns.single()
        assertEquals(listOf("shown <phone>"), turn.tts.displayed)
        assertEquals(listOf("spoken plain"), turn.tts.spoken)
        assertTrue(turn.tts.redacted)

        val trace = TurnTrace(origin = ActionOrigin.VOICE, turnId = 42L)
        trace.turnStarted(atMs = 1000L)
        trace.roundStarted(atMs = 1000L)
        trace.roundTextDelta(atMs = 1150L)
        trace.messageEnqueued("m1", 5, atMs = 1000L)
        trace.messageAudioStarted("m1", atMs = 1100L)
        trace.turnEnded("done", atMs = 2000L)
        recorder.onStageTrace("s1", trace)

        turn = checkNotNull(store.getChain("c1")).turns.single()
        assertEquals(
            listOf(TranscriptStageEventType.MESSAGE_ENQUEUED, TranscriptStageEventType.MESSAGE_AUDIO_STARTED),
            turn.stageEvents.map { it.type },
        )
        assertEquals(1000L, turn.durations.totalMs)
        assertEquals(150L, turn.durations.inputToFirstTextMs)
        assertEquals(100L, turn.durations.firstAudioLatencyMs)

        val unmatched = TurnTrace(origin = ActionOrigin.VOICE, turnId = 999L)
        unmatched.messageEnqueued("m9", 5, atMs = 3000L)
        recorder.onStageTrace("s1", unmatched)
        assertEquals(2, checkNotNull(store.getChain("c1")).turns.single().stageEvents.size)

        val detached = TurnTrace(origin = ActionOrigin.VOICE)
        detached.messageEnqueued("m2", 5, atMs = 4000L)
        recorder.onStageTrace("s1", detached)
        assertEquals(1, checkNotNull(store.getChain("c1")).turns.single().stageEvents.size)
    }
}
