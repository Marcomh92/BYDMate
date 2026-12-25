package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.StripCallSignals
import com.bydmate.app.assistant.testkit.CAR_NOW_MS
import com.bydmate.app.assistant.testkit.CAR_ZONE
import com.bydmate.app.assistant.testkit.GoldenCarHarness
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.voice.VoiceLanguage
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Call scenarios S55–S58 and design rule D-16 through the real call pushes, announcer, call
 * control, Stage, initiative engine and voice bridge ([GoldenCarHarness]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GoldenCarCallsTest {

    private var defaultTimeZone: TimeZone? = null
    private var harness: GoldenCarHarness? = null

    @Before
    fun pinTimeZone() {
        defaultTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(CAR_ZONE))
    }

    @After
    fun tearDown() {
        harness?.close()
        StripCallSignals.publishCallActive(false)
        CallActivityProbe.active = { false }
        defaultTimeZone?.let { TimeZone.setDefault(it) }
    }

    private fun car(): GoldenCarHarness =
        GoldenCarHarness(context = RuntimeEnvironment.getApplication()) {
            setCallsAnnounceIncoming(true)
            setCallsVoiceAnswer(true)
        }.also { harness = it }

    private fun GoldenCarHarness.callState(state: String) {
        link.fake.callState = state
        link.push(
            ContractNames.PUSH_CALLS_STATE,
            """{"state":"$state","number":"+31612345678","name":"Anna","ts_ms":${wall.nowMs()}}""",
        )
    }

    private fun GoldenCarHarness.ringAndAwaitPrompt() {
        callState("ringing")
        awaitSaid(PhraseCatalog().answerPrompt(VoiceLanguage.EN))
    }

    @Test
    fun `S55 missed calls come from the phone and calling back waits for the yes`() {
        val car = car()
        car.llm.enqueue { toolCall("call_history", """{"filter":"missed"}""") }
        car.llm.enqueueText("One missed call. Call back?")
        car.say("Heb ik oproepen gemist?")
        car.awaitSaid("One missed call. Call back?")
        assertEquals(1, car.opCount(ContractNames.OP_CALL_LOG_QUERY))
        assertTrue(llmRequestText(car.llm).contains("Invented Person"))

        car.llm.enqueue { toolCall("call", """{"ref":"c1"}""") }
        car.llm.enqueueText("Call Invented Person?")
        car.say("bel terug")
        car.awaitSaid("Call Invented Person?")
        assertTrue(car.dials.isEmpty())

        car.llm.enqueue { toolCall("call", """{"ref":"c1"}""") }
        car.say("ja")

        P2Harness.awaitTrue(deadlineMs = 10_000) { car.dials.isNotEmpty() }
        assertEquals("+31612345678", car.dials.single().number)
    }

    @Test
    fun `S56 a missed call shows a strip whose Call back dials the caller`() {
        val car = car()
        car.link.push(
            ContractNames.PUSH_CALLS_MISSED,
            """{"number":"+31612345678","name":"Anna","ts_ms":$CAR_NOW_MS}""",
        )
        P2Harness.awaitTrue(deadlineMs = 10_000) { car.strips.isNotEmpty() }

        car.strips.single().onCallBack!!.invoke()

        P2Harness.awaitTrue(deadlineMs = 10_000) { car.dials.isNotEmpty() }
        assertEquals("+31612345678", car.dials.single().number)
        assertTrue(car.speech.heard.toString(), car.speech.said("Anna"))
    }

    @Test
    fun `S57 answer by voice reaches the phone without a model turn and records the call`() {
        val car = car()
        car.ringAndAwaitPrompt()

        car.say("answer")

        P2Harness.awaitTrue(deadlineMs = 10_000) {
            car.opCount(ContractNames.OP_CALL_CONTROL_ANSWER) == 1
        }
        assertTrue("answering is not a model turn", car.llm.requests.isEmpty())

        car.callState("offhook")
        P2Harness.awaitTrue(deadlineMs = 10_000) { car.isCallActive() }
        car.callState("idle")
        P2Harness.awaitTrue(deadlineMs = 10_000) { !car.isCallActive() }
        car.llm.enqueueText("Okay.")
        car.say("Hallo")
        car.awaitSaid("Okay.")
        assertTrue(llmRequestText(car.llm), llmRequestText(car.llm).contains("call with Anna started"))
    }

    @Test
    fun `D16 other words while ringing neither answer nor start a turn`() {
        val car = car()
        car.ringAndAwaitPrompt()

        car.say("Wat is het weer in Utrecht")
        car.say("decline")

        // The decline proves the earlier utterance was consumed by the same window.
        P2Harness.awaitTrue(deadlineMs = 10_000) {
            car.opCount(ContractNames.OP_CALL_CONTROL_DECLINE) == 1
        }
        assertEquals(0, car.opCount(ContractNames.OP_CALL_CONTROL_ANSWER))
        assertTrue(car.llm.requests.isEmpty())
    }

    @Test
    fun `S58 a reminder waits through a long call and is spoken after it, never dropped`() {
        val car = car()
        car.callState("offhook")
        P2Harness.awaitTrue(deadlineMs = 10_000) { car.isCallActive() }
        car.initiative.submit(
            Initiative(
                id = "rem-milk",
                kind = InitiativeKind.REMINDER,
                text = "Reminder: buy milk.",
                createdAtMs = car.wall.nowMs(),
            ),
        )
        car.pumpInitiatives()
        car.advance(10 * 60_000L)
        car.pumpInitiatives()
        assertFalse("silent during the call", car.speech.said("buy milk"))

        car.callState("idle")
        P2Harness.awaitTrue(deadlineMs = 10_000) { !car.isCallActive() }
        car.pumpInitiatives()
        assertFalse("not within the three seconds after the call", car.speech.said("buy milk"))

        car.advance(4_000L)
        P2Harness.awaitTrue(deadlineMs = 10_000) {
            car.pumpInitiatives()
            car.speech.said("buy milk")
        }
    }
}
