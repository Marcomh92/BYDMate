package com.bydmate.app.assistant.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Codec and bounding of one transcript chain: round-trip, defensive decode and the byte caps. */
class SessionTranscriptCodecTest {

    private fun chain(id: String, turns: List<TranscriptTurn>): SessionTranscript = SessionTranscript(
        chainId = id,
        sessionIds = listOf("session-$id"),
        startedWallMs = 1000L,
        endedWallMs = 2000L,
        origin = TurnOrigin.VOICE,
        transport = TranscriptTransport(route = "conn-a", model = "model-a", upstream = "provider-a"),
        compactions = listOf(TranscriptCompaction(atMs = 1500L, digest = "digest")),
        turns = turns,
    )

    private fun richTurn(): TranscriptTurn = TranscriptTurn(
        turnId = "42", origin = TurnOrigin.VOICE, startedWallMs = 1000L, endedWallMs = 1900L,
        outcome = "completed", failure = AssistantFailure.HARD_DEADLINE,
        input = TranscriptInput(text = "a/b \"quoted\" \\ path", source = "voice", kind = "utterance", redacted = true),
        llmOutput = TranscriptLlmOutput(
            text = "reply / text", unspoken = listOf("not spoken"), reasoning = listOf("reasoning / one"), redacted = true,
        ),
        tts = TranscriptTts(spoken = listOf("spoken line"), displayed = listOf("shown"), redacted = true),
        rounds = listOf(
            TranscriptRound(
                index = 1, ttftMs = 120L, durationMs = 900L, promptTokens = 10, completionTokens = 3,
                cachedTokens = 4, metadataBytes = 55, finishReason = "stop",
                failure = AssistantFailure.BAD_REQUEST, httpBody = "slash/path \"error\"",
            ),
        ),
        tools = listOf(
            TranscriptTool(
                callId = "call-1", name = "place_details", argumentsJson = "{\"q\":\"cafe\"}", status = "not_found",
                ok = false, endsTurn = false, resultJson = "{\"status\":\"not_found\"}", durationMs = 33L,
                errorKind = "not_found", redacted = true,
            ),
        ),
        stageEvents = listOf(
            TranscriptStageEvent(TranscriptStageEventType.MESSAGE_ENQUEUED, atMs = 1100L),
            TranscriptStageEvent(
                type = TranscriptStageEventType.CARD_SHOWN, atMs = 1200L, enqueueToAudioMs = 40L,
                cardId = "k1", kind = "entity",
            ),
        ),
        safetyDecisions = listOf(TranscriptSafetyDecision(kind = "gate", subject = "open_window", decision = "allowed")),
        errors = listOf(
            TranscriptError(
                atMs = 1800L, kind = "llm", message = "boom / failed", failure = AssistantFailure.NO_CONNECTION,
                errorKind = "IOException", redacted = true,
            ),
        ),
        durations = TranscriptDurations(
            inputToFirstTextMs = 120L, firstAudioMs = 200L, toolMs = 33L, totalMs = 900L, firstAudioLatencyMs = 320L,
        ),
        redacted = true,
    )

    @Test
    fun `encode and decode round-trip every field`() {
        val original = chain("chain-1", listOf(richTurn()))
        val decoded = SessionTranscriptCodec.decode(SessionTranscriptCodec.encode(original))
        assertEquals(original, decoded)
        assertEquals(original, SessionTranscriptCodec.decodeStore(SessionTranscriptCodec.encodeStore(listOf(original))).single())
    }

    @Test
    fun `decode returns null for malformed JSON unknown schema and unknown origin`() {
        val encoded = SessionTranscriptCodec.encode(chain("chain-1", listOf(richTurn())))
        assertNull(SessionTranscriptCodec.decode("{not json"))
        assertNull(SessionTranscriptCodec.decode(""))

        val futureSchema = JSONObject(encoded).put("schemaVersion", 99)
        assertNull(SessionTranscriptCodec.decode(futureSchema.toString()))

        val futureOrigin = JSONObject(encoded).put("origin", "TELEPATHY")
        assertNull(SessionTranscriptCodec.decode(futureOrigin.toString()))
    }

    @Test
    fun `decodeStore skips unreadable chains and rejects foreign schema versions`() {
        val good = SessionTranscriptCodec.toJson(chain("good", listOf(richTurn())))
        val badOrigin = SessionTranscriptCodec.toJson(chain("bad", listOf(richTurn()))).put("origin", "TELEPATHY")
        val array = JSONArray().put(good).put(badOrigin).put(42)
        val raw = JSONObject().put("schemaVersion", 1).put("chains", array).toString()
        assertEquals(listOf("good"), SessionTranscriptCodec.decodeStore(raw).map { it.chainId })

        val future = JSONObject().put("schemaVersion", 7).put("chains", array).toString()
        assertTrue(SessionTranscriptCodec.decodeStore(future).isEmpty())
        assertTrue(SessionTranscriptCodec.decodeStore("{\"schemaVersion\":1}").isEmpty())
    }

    @Test
    fun `decode skips turns and stage events with unknown enum values`() {
        val encoded = JSONObject(SessionTranscriptCodec.encode(chain("chain-1", listOf(richTurn(), richTurn()))))
        val turns = encoded.getJSONArray("turns")
        turns.getJSONObject(0).put("origin", "TELEPATHY")
        val kept = turns.getJSONObject(1)
        kept.getJSONArray("stageEvents").getJSONObject(0).put("type", "SOMETHING_ELSE")
        kept.getJSONArray("rounds").getJSONObject(0).put("failure", "no_such_failure")
        kept.getJSONArray("errors").getJSONObject(0).put("failure", "also_unknown")

        val decoded = SessionTranscriptCodec.decode(encoded.toString())
        assertNotNull(decoded)
        assertEquals(1, decoded?.turns?.size)
        assertEquals(1, decoded?.turns?.single()?.stageEvents?.size)
        assertNull(decoded?.turns?.single()?.rounds?.single()?.failure)
        assertNull(decoded?.turns?.single()?.errors?.single()?.failure)
        assertEquals("IOException", decoded?.turns?.single()?.errors?.single()?.errorKind)
    }

    @Test
    fun `bounded keeps the newest turns fields lists and session ids within caps`() {
        val lightTurns = (0..100).map { index -> TranscriptTurn(turnId = "t$index", origin = TurnOrigin.VOICE) }
        val cappedTurns = SessionTranscriptCodec.bounded(chain("many", lightTurns))
        assertEquals(100, cappedTurns.turns.size)
        assertEquals("t1", cappedTurns.turns.first().turnId)
        assertEquals("t100", cappedTurns.turns.last().turnId)

        val heavyTurn = richTurn().copy(
            input = TranscriptInput(text = "x".repeat(3000)),
            rounds = (0..70).map { round -> TranscriptRound(index = round) },
            stageEvents = (0..250).map { TranscriptStageEvent(TranscriptStageEventType.MESSAGE_ENQUEUED, it.toLong()) },
        )
        val cappedTurn = SessionTranscriptCodec.bounded(chain("one", listOf(heavyTurn))).turns.single()
        assertEquals(2000, cappedTurn.input.text.length)
        assertTrue(cappedTurn.input.text.endsWith("..."))
        assertEquals(64, cappedTurn.rounds.size)
        assertEquals(7, cappedTurn.rounds.first().index)
        assertEquals(200, cappedTurn.stageEvents.size)

        val oversized = chain("c".repeat(200), listOf(richTurn())).copy(
            sessionIds = listOf("s1", "", "s1", "s".repeat(200)) + (0..40).map { "extra-$it" },
            transport = TranscriptTransport(route = "r".repeat(200), model = "", upstream = null),
            compactions = (0..20).map { TranscriptCompaction(it.toLong(), "d".repeat(3000)) },
        )
        val bounded = SessionTranscriptCodec.bounded(oversized)
        assertEquals(120, bounded.chainId.length)
        assertEquals(16, bounded.compactions.size)
        assertEquals(2000, bounded.compactions.last().digest.length)
        assertFalse(bounded.sessionIds.contains(""))
        assertEquals(bounded.sessionIds.size, bounded.sessionIds.distinct().size)
        assertTrue(bounded.sessionIds.all { it.length <= 120 })
        assertEquals(32, bounded.sessionIds.size)
        assertEquals(120, bounded.transport.route?.length)
        assertNull(bounded.transport.model)
    }

    @Test
    fun `bounded drops oldest turns of a slash-heavy chain until the encoded size fits`() {
        val slashes = "/".repeat(2000)
        val turns = (0 until 100).map { index ->
            richTurn().copy(
                turnId = "t$index",
                input = TranscriptInput(text = slashes),
                llmOutput = TranscriptLlmOutput(text = slashes),
                tools = listOf(TranscriptTool(resultJson = slashes, argumentsJson = "\"/\"")),
                rounds = listOf(TranscriptRound(index = 1, httpBody = slashes)),
                stageEvents = emptyList(),
                errors = emptyList(),
                safetyDecisions = emptyList(),
            )
        }
        val bounded = SessionTranscriptCodec.bounded(chain("slashy", turns))
        val bytes = SessionTranscriptCodec.encode(bounded).toByteArray(Charsets.UTF_8).size
        assertTrue("encoded $bytes bytes over the chain cap", bytes <= SessionTranscriptLimits.MAX_CHAIN_BYTES)
        assertTrue(bounded.turns.isNotEmpty())
        assertEquals("t99", bounded.turns.last().turnId)
        assertFalse(SessionTranscriptCodec.fitsChainBytes(chain("slashy", turns)))
        assertTrue(SessionTranscriptCodec.fitsChainBytes(bounded))

        val slashTurn = richTurn().copy(input = TranscriptInput(text = "/".repeat(99_000)))
        assertFalse(SessionTranscriptCodec.fitsChainBytes(chain("slashes", listOf(slashTurn))))
    }

    @Test
    fun `bounded compacts a single oversized turn instead of dropping it`() {
        val heavy = "/".repeat(2000)
        val turn = richTurn().copy(
            input = TranscriptInput(text = heavy),
            llmOutput = TranscriptLlmOutput(
                text = heavy,
                unspoken = (0..15).map { heavy },
                reasoning = (0..15).map { heavy },
            ),
            tts = TranscriptTts(spoken = (0..15).map { heavy }, displayed = (0..15).map { heavy }),
            rounds = (1..64).map { TranscriptRound(index = it, httpBody = heavy) },
            tools = (0..64).map { TranscriptTool(argumentsJson = heavy, resultJson = heavy) },
            stageEvents = (0..200).map { TranscriptStageEvent(TranscriptStageEventType.MESSAGE_ENQUEUED, it.toLong()) },
        )
        val bounded = SessionTranscriptCodec.bounded(chain("heavy", listOf(turn)))
        assertEquals(1, bounded.turns.size)
        assertEquals(8, bounded.turns.single().rounds.size)
        assertEquals(8, bounded.turns.single().tools.size)
        assertEquals(32, bounded.turns.single().stageEvents.size)
        assertTrue(bounded.turns.single().input.text.length <= 300)
        val bytes = SessionTranscriptCodec.encode(bounded).toByteArray(Charsets.UTF_8).size
        assertTrue(bytes <= SessionTranscriptLimits.MAX_CHAIN_BYTES)
    }

    @Test
    fun `fitsPublish accepts capped chains and rejects over-long or blank session ids`() {
        val small = chain("small", listOf(richTurn()))
        assertTrue(SessionTranscriptCodec.fitsPublish(small))

        val longSession = small.copy(sessionIds = listOf("s".repeat(121)))
        assertFalse(SessionTranscriptCodec.fitsPublish(longSession))
        assertTrue(SessionTranscriptCodec.fitsPublish(SessionTranscriptCodec.bounded(longSession)))

        val blankSession = small.copy(sessionIds = listOf("s1", ""))
        assertFalse(SessionTranscriptCodec.fitsPublish(blankSession))
        assertEquals(listOf("s1"), SessionTranscriptCodec.bounded(blankSession).sessionIds)

        val longChain = small.copy(chainId = "c".repeat(121))
        assertFalse(SessionTranscriptCodec.fitsPublish(longChain))
        assertEquals(120, SessionTranscriptCodec.bounded(longChain).chainId.length)
    }
}
